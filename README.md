# LedgerGuard

[![CI](https://github.com/Manasva504/LedgerGuard/actions/workflows/ci.yml/badge.svg)](https://github.com/Manasva504/LedgerGuard/actions/workflows/ci.yml)

A payments backend that never loses or double-applies money, and scores every payment for fraud in real time with a model trained and measured in this project.

> **Status: M4b, analyst desk.** Every payment is scored by the fraud model (M3, in [`risk-service/`](risk-service/)) before money moves. When the risk service is down, slow or answers nonsense, LedgerGuard's own fallback rules decide, and no payment fails because of it. Risky payments are held in a SUSPENSE account until an analyst approves or declines them, and a live dashboard shows it all as it happens. Since M4b each held payment belongs to one analyst, within a cap, or waits in a shared queue ordered by deadline and risk; cases move when an analyst decides, lets a lease run out or goes off duty ([analyst desk](#analyst-desk)). See the [roadmap](#roadmap).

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
| Dashboard | One HTML page, plain JavaScript and SVG, fed by server-sent events; no build step |
| CI | GitHub Actions |

## Prerequisites

- JDK 25, for example [Eclipse Temurin 25](https://adoptium.net/), with `JAVA_HOME` pointing at it
- [Docker Desktop](https://www.docker.com/products/docker-desktop/) (on Windows, with WSL 2), running
- [Python 3.14](https://www.python.org/downloads/), for the risk service: the demo and one Java test (`RealRiskServiceTest`) run it
- Git

You don't need to install Maven: `mvnw` downloads the right version the first time it runs.

## The demo: one command

On Windows, from the repository root:

```powershell
.\demo.cmd
```

It checks Docker, Java and Python, creates `risk-service\.venv` on the first run, starts PostgreSQL (`docker compose`), the risk service and the app, opens **http://localhost:8081/dashboard**, starts a traffic generator sending 20 payments a second, and starts five simulated analysts (Asha, Ravi, Neha, Arjun and Priya) and their supervisor, Meera, who work the review desk. Then:

| Command | What it does |
|---|---|
| `.\demo.cmd risk-stop` | Kills the risk service. Within a few payments the breaker opens and the fallback rules decide everything; nothing fails. |
| `.\demo.cmd risk-start` | Starts it again. The breaker's next trial call succeeds and the model decides again. |
| `.\demo.cmd analysts-stop` | Stops the simulated analysts and puts them off duty: their cases go to the shared queue, and new ones wait there. Put an analyst back on duty on the dashboard and act as them. |
| `.\demo.cmd analysts-start` | Starts the simulated analysts again: they go on duty and take queued cases. |
| `.\demo.cmd status` | What is running, who is deciding, the review desk, whether reconciliation is clean, the latest traffic and analyst numbers |
| `.\demo.cmd stop` | Stops everything and prints the traffic mix and what the simulated analysts did. The database container keeps its data. |

The app runs on port **8081** (8080 is often taken); pass `-Port` to choose another, for example `.\demo.cmd start -Port 8082`. The risk service runs on 8090, or on the next free port up to 8099 if 8090 is taken (the script says which). Other options: `-Rate 50`, `-Analysts Asha,Ravi,Neha,Arjun,Priya`, `-NoTraffic`, `-NoAnalysts` (no simulated analysts: work the cases yourself on the dashboard), `-NoBrowser`. Logs and process IDs are in `target\demo\`.

The demo runs the desk faster than the defaults, so that things happen while you watch: a lease of 60 s instead of 15 min, a deadline 10 min after the payment instead of 2 h, and 1-minute deadline slots instead of 5.

**The traffic** (`demo/traffic.py`, standard library only) aims for this mix. Below is what it actually produced in one run of 215 s, during which the risk service was killed for about 50 s and restarted:

| Kind | Target | Sent | Outcomes |
|---|---:|---:|---|
| Everyday: ₹100 to ₹5,000 between established accounts | 85% | 3,665 (85.2%) | POSTED by the model 2,791; POSTED by the fallback 874 |
| Large: ₹1,00,000 to ₹2,50,000 | 6% | 262 (6.1%) | POSTED by the model 189; REVIEW by the fallback, `LARGE_AMOUNT` 73 |
| A fresh account's whole balance to a never-paid account | 3% | 121 (2.8%) | DECLINED by the model 101; by the fallback, `EMPTIES_ACCOUNT_TO_NEW_PAYEE` 20 |
| 99.9% of a fresh account's balance to a never-paid account | 2% | 78 (1.8%) | REVIEW by the model 63; by the fallback, `MOST_OF_BALANCE` 15 |
| More than the balance | 2% | 93 (2.2%) | DECLINED, `INSUFFICIENT_FUNDS` 93 |
| A replay of an earlier request | 2% | 85 (2.0%) | the original response each time, with `Idempotent-Replayed: true` |

4,304 requests, none answered with anything but 201, and reconciliation clean each time it was checked: during the outage, after the restart and at the end. Run it on its own with `python demo/traffic.py --help`; its default target is `http://127.0.0.1:8081`.

**The simulated analysts** (`demo/analysts.py`, standard library only) play Asha, Ravi, Neha, Arjun and Priya on the [analyst desk](#analyst-desk), and Meera, their supervisor. Each analyst takes, among their own cases, the one whose lease ends first, and thinks about it for a random time (lognormal, median 6 s). They approve about 70% and decline the rest. They extend the lease when the thinking would run past it, and now and then anyway. They forget 5% of their cases until the lease runs out. About every 240 s each takes a break of 20 to 60 s, one analyst at a time. Meera looks at the desk about every 15 s and moves at most one case each time (`MANUAL`): a case never extended whose lease ends within 15 s, before it times out; otherwise, when one analyst has at least two open cases more than another, one of the busier analyst's cases. `--seed` (default 1) makes a run repeatable; `python demo/analysts.py --help` lists the options. Below is one 5-minute run against a fresh database, at 20 payments a second:

| What | Result |
|---|---|
| Payments that entered review | 105: 102 decided (62 approved, 40 declined); 3 with an analyst at the end, none in the queue |
| Shared queue | empty in all 30 samples, taken every 10 s; at most 2 open cases per analyst |
| Assignments | 110: 105 straight to an analyst as the payment entered review, 3 moved by Meera, 1 handed over by an analyst going on a break, 1 after a lease ran out |
| Leases | 11 extended once, none twice; 1 ran out (`TIMEOUT`), and the case went straight to another analyst |
| Breaks | 4, which moved 1 case, to another analyst; the other three started with no open cases |
| From review to decision | p50 7.4 s, p90 12.9 s, max 65.2 s |
| Errors | none: 6,004 payment requests all answered 201, no desk call refused or failed, reconciliation clean |

A 12-minute run with the same settings also ended with the queue empty. Meera moved 21 cases, 7 of them about to time out. All 7 cases moved by breaks and all 6 timed-out cases went straight to another analyst.

A demo database from before M4b may already hold many payments in review. They are overdue, so they come first, and the analysts work through them before any new case. `docker compose down -v` deletes the demo database, with everything in it, for a fresh start.

## Run it locally

The commands are for Windows PowerShell. On macOS or Linux, use `./mvnw` instead of `.\mvnw` and `curl` instead of `curl.exe`.

```powershell
git clone https://github.com/Manasva504/LedgerGuard.git
cd LedgerGuard
docker compose up -d --wait   # start PostgreSQL on localhost:5432 and wait until it is ready
.\mvnw spring-boot:run        # start the app on http://localhost:8080
```

If port 8080 is already in use, choose another port for this terminal session first: `$env:SERVER_PORT = '8081'`.

Without the risk service, every payment is decided by the fallback rules. To score with the model, start it in another terminal (setup in [its README](risk-service/README.md#setup)); the app expects it on `http://127.0.0.1:8090`, or at the URL in `LEDGERGUARD_RISK_URL`:

```powershell
cd risk-service
.\.venv\Scripts\python.exe -m uvicorn risk_service.app:app --host 127.0.0.1 --port 8090 --timeout-keep-alive 30
```

The app listens on `127.0.0.1` only (`server.address` in `application.properties`), so it is reachable from this machine but not from the network, like the database port. This matters because nothing has authentication yet: not the payments API, not the admin-style endpoints for funding, reconciliation and reviews, and not the dashboard.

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

**Where held money waits.** A second system account, `SUSPENSE`, holds the money of payments in review ([review holds](#review-holds)). It can never go below zero, and its balance always equals the total of the payments in `REVIEW`.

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
- payments without their idempotency record, and payments whose journal entries do not move exactly the payment's amount along its path: sender to receiver for POSTED; sender to SUSPENSE for a hold, then SUSPENSE to the receiver or back to the sender after the review;
- a SUSPENSE balance that differs from the total of the payments in `REVIEW` (`clean` is false then too).

It runs in a read-only transaction and never changes anything.

```powershell
curl.exe http://localhost:8080/admin/reconciliation
```

```json
{
  "checkedAt": "2026-12-05T08:30:00.123456Z",
  "clean": true,
  "accountsChecked": 2,
  "journalEntriesChecked": 0,
  "paymentsChecked": 0,
  "totalBalancePaise": 0,
  "balanceMismatches": [],
  "unbalancedEntries": [],
  "negativeCustomerAccounts": [],
  "paymentProblems": [],
  "suspenseBalancePaise": 0,
  "reviewCount": 0,
  "reviewTotalPaise": 0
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
| `GET /payments/{id}` | Reads a payment, with its current status | 200 |
| `GET /admin/reviews` | Admin-style: the payments held for review, most urgent first, with their analysts ([review holds](#review-holds)) | 200 |
| `POST /admin/reviews/{id}/approve`, `/decline` | Admin-style: the assigned analyst's decision on a held payment | 200 |
| `/admin/analysts`, `/admin/reviews/{id}/extend`, `/reassign`, `/assignments`, `/admin/assignments/recent` | Admin-style: the [analyst desk](#analyst-desk): analysts, duty, leases, reassignment, history | 200, 201 |
| `GET /admin/stats`, `/admin/risk`, `/admin/events` | Admin-style: the [live dashboard](#live-dashboard)'s data | 200 |

```powershell
$base = 'http://localhost:8080'
$asha = Invoke-RestMethod -Method Post "$base/accounts" -ContentType application/json -Body '{"name":"Asha"}'
$ravi = Invoke-RestMethod -Method Post "$base/accounts" -ContentType application/json -Body '{"name":"Ravi"}'
Invoke-RestMethod -Method Post "$base/accounts/$($asha.id)/fund" -ContentType application/json -Body '{"amountPaise":100000}'

$key  = [guid]::NewGuid().ToString()
$body = @{ fromAccountId = $asha.id; toAccountId = $ravi.id; amountPaise = 2550 } | ConvertTo-Json
Invoke-RestMethod -Method Post "$base/payments" -ContentType application/json -Headers @{ 'Idempotency-Key' = $key } -Body $body
```

An account (`POST /accounts` returns it with HTTP 201 and `Location: /accounts/3`; accounts 1 and 2 are the system accounts `FUNDING` and `SUSPENSE`):

```json
{"id":3,"name":"Asha","type":"CUSTOMER","currency":"INR","balancePaise":0,"createdAt":"2026-12-05T10:15:30.123456Z"}
```

A funding (`POST /accounts/3/fund`, HTTP 200):

```json
{"accountId":3,"amountPaise":100000,"balancePaise":100000,"journalEntryId":1}
```

A payment (`POST /payments`, HTTP 201 and `Location: /payments/1`), scored by the model:

```json
{"id":1,"fromAccountId":3,"toAccountId":4,"amountPaise":2550,"currency":"INR","status":"POSTED",
 "declineReason":null,"journalEntryId":2,
 "risk":{"decidedBy":"MODEL","band":"ALLOW","score":2.4283914535772055E-4,
         "reasonCodes":[{"code":"DESTINATION_BALANCE","value":0,"contribution":0.6875},
                        {"code":"DESTINATION_PRIOR_PAYMENTS","value":0,"contribution":0.0574}],
         "modelVersion":"xgb-07f0c1d8942f","fallbackReason":null,"fallbackDetail":null},
 "review":null,"createdAt":"2026-12-05T10:16:00.000001Z","updatedAt":"2026-12-05T10:16:00.000001Z"}
```

**Payments are decided before money moves.** A payment's `status` is one of:
- `POSTED`: money moved from the sender to the receiver; `journalEntryId` is set.
- `REVIEW`: the money left the sender and waits in `SUSPENSE` until an analyst decides; `review` is set ([review holds](#review-holds)).
- `DECLINED`: no money moved; `declineReason` says why: `INSUFFICIENT_FUNDS`, `RISK_DECLINED` (the risk decision) or `REVIEW_DECLINED` (an analyst declined it; the held money went back).

A declined or held payment is still a payment: it is stored and returned with HTTP 201, and clients must read `status`. `risk` records who decided and why ([risk scoring](#risk-scoring-and-fallback)); it is null only for `INSUFFICIENT_FUNDS`, which is decided before scoring.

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
| 403 | `NOT_ASSIGNEE` | Approve, decline or extend by an analyst who is not the case's assignee. `details` has `paymentId`, `analyst`, `assignee` (null when the case is in the shared queue) and `leaseExpiresAt` |
| 404 | `ACCOUNT_NOT_FOUND` | `GET /accounts/{id}` or `POST /accounts/{id}/fund` for an account that does not exist |
| 404 | `PAYMENT_NOT_FOUND` | `GET /payments/{id}`, or a review decision, for a payment that does not exist |
| 404 | `ANALYST_NOT_FOUND` | `GET /admin/analysts/{id}`, its cases or its duty, for an analyst that does not exist |
| 404 | `NOT_FOUND` | No such endpoint |
| 405 | `METHOD_NOT_ALLOWED` | Wrong HTTP method; `details.allowed` lists the right ones |
| 406 | `NOT_ACCEPTABLE` | The client does not accept JSON |
| 409 | `IDEMPOTENCY_KEY_REUSED` | The key was already used for a different payment request |
| 409 | `PAYMENT_NOT_IN_REVIEW` | Approve or decline for a payment that is not in `REVIEW`: never held, or already decided. `details` has `paymentId`, `status` and `reviewedBy` |
| 409 | `LEASE_EXPIRED` | Approve, decline or extend by the assignee at or after the lease's expiry; the case is being reassigned. `details` has `paymentId`, `analyst` and `leaseExpiresAt` |
| 409 | `EXTENSION_LIMIT_REACHED` | A third extension of the same assignment. `details` has `paymentId`, `analyst`, `extensions` and `leaseExpiresAt` |
| 409 | `ANALYST_EXISTS` | `POST /admin/analysts` with a name that exists, ignoring case. `details` has `name`, `existingId` and `existingName` |
| 409 | `ANALYST_OFF_DUTY`, `ANALYST_AT_CAP`, `ALREADY_ASSIGNED` | A manual reassignment to an analyst who is off duty, at their cap, or already the assignee. `details` has `paymentId`, `to`, `onDuty`, `openCases` and `maxOpenCases` |
| 415 | `UNSUPPORTED_MEDIA_TYPE` | The body is not `application/json` |
| 422 | `UNKNOWN_ACCOUNT` | A payment names an account that does not exist; `details.field` says which side |
| 422 | `ACCOUNT_NOT_CUSTOMER` | A payment involves a system account (`FUNDING` or `SUSPENSE`), or someone tries to fund one |
| 422 | `UNKNOWN_ANALYST` | A decision, extension or reassignment naming an analyst that does not exist. `details` has `field` (`analyst` or `to`) and `name` |
| 503 | `RETRY_LATER` | Waited more than 5 s for another request with the same key or on the same accounts, analyst or review case, or a manual reassignment found the case moving three times. Nothing was changed; comes with `Retry-After: 1`. |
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

**How it works.** The risk service is called first, with no transaction open ([risk scoring](#risk-scoring-and-fallback)). Then everything that writes happens in **one database transaction** (D5):
1. take a lock on the key (a PostgreSQL advisory lock), which makes concurrent requests with the same key wait;
2. look for a stored response under the key;
3. lock both accounts (and `SUSPENSE` for a hold), check funds, check that the scored facts are still current, and decide (D6);
4. write the journal entry and postings: sender to receiver if POSTED, sender to `SUSPENSE` if REVIEW;
5. write the payment, with its risk decision;
6. write the idempotency record, containing a SHA-256 hash of the request's values and the exact response body;
7. commit.

Before any of this, a stored response is looked up once without a lock, so a replay never calls the risk service. A crash before the commit leaves nothing behind, so the retry runs normally. A crash after the commit leaves the stored response, so the retry replays it. A replay returns the response as it was first sent: a payment approved since then still replays as `REVIEW`, and `GET /payments/{id}` shows its current status.

The database also enforces this, in `V3__payments.sql` and `V4__risk_scoring.sql`:
- a deferred trigger refuses to commit a payment without its idempotency record, or whose journal entries do not match its status and amount;
- the key's primary key means that even a bug that skipped the lock could not store two payments under one key;
- payments are never deleted and change only once, from `REVIEW` to `POSTED` or `DECLINED`, with the entry that goes with it; stored responses never change;
- check constraints tie each payment to its risk decision: a model decision has a score and a model version, a fallback decision a reason, and the band fixes the outcome (ALLOW only `POSTED`, DECLINE only `RISK_DECLINED`, REVIEW always with its hold entry).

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

## Risk scoring and fallback

Every payment the sender can afford is scored by the risk service before money moves (D6), and its band decides the payment:

| Band | Payment | Money |
|---|---|---|
| ALLOW | `POSTED` | sender to receiver |
| REVIEW | `REVIEW` | sender to `SUSPENSE`, until an analyst decides ([review holds](#review-holds)) |
| DECLINE | `DECLINED`, `RISK_DECLINED` | none |

A payment the sender cannot afford is declined with `INSUFFICIENT_FUNDS` without being scored.

**Scoring before locking.** The HTTP call holds no lock and no transaction (`PaymentService`):
1. Look up the idempotency key without a lock; a stored response is replayed at once.
2. Read the facts in one statement, without locks: both balances, the POSTED payments into the receiver, and the database clock's hour in Asia/Kolkata.
3. Call the risk service.
4. In one transaction: lock the key, then the accounts in ascending ID order (with `SUSPENSE` if the band is REVIEW), and check funds on the locked balances. Then check that the sender's locked balance and the hour are still the ones that were scored. If they are, follow the band. If not, roll back and go back to step 2.
5. If the third attempt still finds them changed, the fallback rules decide under the lock, on the locked values (fallback reason `CONTENDED`).

So the funds check always uses locked balances, and the model always scored the balance the payment is made with. Only a payment racing others from the same sender pays for a second call.

**When the risk service fails** (D7). The call has one deadline of 150 ms, connecting included, and the answer must be exactly a valid score: the four fields, a score from 0 to 1, a known band, at most 3 known reason codes, a well-formed model version, at most 8 KiB. If the service is down, slow, answers an HTTP error or anything invalid, or the circuit breaker is open, the fallback rules decide instead: **no payment fails because the risk service failed.** The breaker opens after 5 failures in a row, stays open 10 s, then lets one payment's call through as a trial, so a dead service costs at most 150 ms on 5 payments, then on 1 payment every 10 s. The breaker only closes on a successful call, so with no payments it stays open after the service is back. The settings are in `application.properties`, each with its reasons.

**Fallback rules `fallback-v1`** (`FallbackRules`), first match wins:

| Rule | Band | Reason code |
|---|---|---|
| Amount at least ₹1,00,000 | REVIEW | `LARGE_AMOUNT` |
| The whole balance, to an account never paid before | DECLINE | `EMPTIES_ACCOUNT_TO_NEW_PAYEE` |
| At least 90% of the balance | REVIEW | `MOST_OF_BALANCE` |
| Anything else | ALLOW | none |

**What is recorded.** Every payment says who decided it and why, in its `risk` object. Two real examples, from the demo:

```json
"risk":{"decidedBy":"MODEL","band":"REVIEW","score":0.0010515222093090415,
        "reasonCodes":[{"code":"DESTINATION_BALANCE","value":0,"contribution":0.7196},
                       {"code":"DESTINATION_PRIOR_PAYMENTS","value":0,"contribution":0.0585}],
        "modelVersion":"xgb-07f0c1d8942f","fallbackReason":null,"fallbackDetail":null}
```

```json
"risk":{"decidedBy":"FALLBACK","band":"REVIEW","score":null,
        "reasonCodes":[{"code":"LARGE_AMOUNT","value":17680000,"contribution":null}],
        "modelVersion":null,"fallbackReason":"UNAVAILABLE","fallbackDetail":"ConnectException"}
```

`fallbackReason` is `TIMEOUT`, `UNAVAILABLE`, `HTTP_ERROR`, `INVALID_RESPONSE`, `CIRCUIT_OPEN` or `CONTENDED`; `fallbackDetail` says what happened, in at most 300 characters.

## Review holds

A payment in `REVIEW` has already left the sender: a `REVIEW_HOLD` entry moved its amount to `SUSPENSE`. The receiver gets nothing yet. An analyst then decides (D8):

| Method and path | What it does | Journal entry |
|---|---|---|
| `GET /admin/reviews` | Every payment in `REVIEW`, most urgent first (at most 200 shown), with its analyst or its place in the queue; the count, the total and the `SUSPENSE` balance, all read from one snapshot ([analyst desk](#analyst-desk)) | none |
| `POST /admin/reviews/{id}/approve` | `REVIEW` to `POSTED`: the money goes to the receiver | `REVIEW_RELEASE`: `SUSPENSE` to receiver |
| `POST /admin/reviews/{id}/decline` | `REVIEW` to `DECLINED`, `REVIEW_DECLINED`: the money goes back | `REVIEW_RETURN`: `SUSPENSE` to sender |

Both POSTs take `{"analyst":"asha"}` and work only for the case's current assignee, before the lease runs out ([analyst desk](#analyst-desk)). They return the payment, now with the outcome in its `review` object; `reviewedBy` is the analyst's name as stored:

```json
"review":{"holdEntryId":87,"outcome":"APPROVED","reviewedBy":"Asha","reviewedAt":"2026-12-08T06:54:04.752581Z","returnEntryId":null}
```

- **Exactly one decision.** A decision locks the analyst's row, then the payment's. Another analyst gets 403 `NOT_ASSIGNEE`, or 409 `PAYMENT_NOT_IN_REVIEW` once the case is decided. When the assignee sends two decisions at once, the second waits, finds the payment no longer in `REVIEW`, and gets 409 `PAYMENT_NOT_IN_REVIEW`, with who decided in `details.reviewedBy`. Underneath, a database trigger allows only `REVIEW` to `POSTED` or `DECLINED`, once.
- **Replays.** Retrying the payment's Idempotency-Key after the review still returns the stored `REVIEW` response; `GET /payments/{id}` shows the current status.
- **Reconciliation** checks that the `SUSPENSE` balance equals the total of the payments in `REVIEW`, and that each held, released and returned payment has exactly its entries.

> **Warning:** the review endpoints have **no authentication**: `analyst` must name a known analyst, but anyone can send any analyst's name. Like everything else here, they are only safe because the app listens on `127.0.0.1`.

## Analyst desk

Since M4b, every payment in `REVIEW` belongs to one analyst, or waits in a shared queue. Cases are pushed to analysts as they arrive and moved again when something changes ("push with rebalancing"); analysts don't pick cases.

**Analysts.** Each has a name (unique, compared ignoring case), an on-duty flag and a cap on open cases (default 5). The names in `ledgerguard.analysts` (for example `Asha,Ravi,Neha`) are created at startup, on duty, if they don't exist yet; more can be added, and duty changed, while the app runs.

**Who gets a case.** The on-duty analyst with the fewest open cases who is under their cap; a tie goes to the one assigned least recently. When nobody has room, the case waits in the shared queue. A case is routed after the payment's own transaction commits, in a transaction of its own: if routing fails, the payment is still made and the case waits in the queue for the desk job.

**The queue's order.** Every case has a deadline: the time it entered `REVIEW` plus the SLA (`ledgerguard.review.sla`, default 2 h). Deadlines are compared in slots (`deadline-slot`, default 5 min), so cases due in the same slot count as equally urgent. Within a slot, cases decided by the fallback rules (which have no score) come first, then the higher risk score, the larger amount and the older payment. With one SLA for every case, comparing exact deadlines would just be first come, first served.

**Rebalancing.** A case changes hands when:
- an analyst decides a case: the most urgent queued case goes to them (`AUTO`);
- a lease runs out (`ledgerguard.review.lease`, default 15 min): the desk job, which runs every second, takes the case back and hands it to someone else with room, or to the queue (`TIMEOUT`). It does not go back to the same analyst for one lease period;
- an analyst goes off duty: each of their cases, in payment ID order, goes to the least-loaded other analyst with room, or to the queue (`OFF_DUTY`);
- a supervisor moves it to a named analyst who is on duty and under their cap (`MANUAL`, with the supervisor's name recorded).

An analyst coming on duty, or added on duty, takes queued cases up to their cap.

**Leases.** The assignee can extend a running lease by one more lease period, at most twice per assignment, and only before it expires. A decision at or after the expiry is refused with 409 `LEASE_EXPIRED`, and the case is reassigned.

**Only the assignee decides.** `POST /admin/reviews/{id}/approve` or `/decline` with `{"analyst":"asha"}` works only for the case's current assignee, before the lease expires. The name is matched ignoring case, and `reviewedBy` records the analyst's name as stored (`Asha`). Everyone else gets 403 `NOT_ASSIGNEE`, which names the assignee, or says the case is in the shared queue.

**History.** Every assignment is kept: who had the case, why it started (`AUTO`, `TIMEOUT`, `OFF_DUTY`, `MANUAL`), when the lease ran out, how many times it was extended and the latest expiry, and when and why it ended (`DECIDED`, `TIMEOUT`, `OFF_DUTY`, `MANUAL`). The rows are append-only: an assignment can only be extended, or ended once.

| Method and path | What it does | Success |
|---|---|---|
| `GET /admin/analysts` | Every analyst: on duty, open cases and cap, cleared today, the age of their oldest open case; and the shared queue's size and longest wait | 200 |
| `POST /admin/analysts` | Adds an analyst: `{"name":"Kiran","maxOpenCases":5,"onDuty":true}`, the last two optional. Returns the analyst and the cases they took (`moves`) | 201 |
| `GET /admin/analysts/{id}` | One analyst | 200 |
| `POST /admin/analysts/{id}/duty` | `{"onDuty":false}`: off duty, their cases go to others or the queue; `{"onDuty":true}`: on duty, takes queued cases. Returns the analyst and the cases that moved | 200 |
| `GET /admin/analysts/{id}/cases` | The analyst's open cases, with their leases | 200 |
| `GET /admin/reviews` | Every payment in `REVIEW`, most urgent first (at most 200), each with its assignment or its place in the queue, deadline and wait; with the count, total and `SUSPENSE` balance, and how many are assigned and queued, all from one snapshot | 200 |
| `POST /admin/reviews/{id}/extend` | `{"analyst":"Asha"}`: the assignee adds one lease period. Returns the assignment | 200 |
| `POST /admin/reviews/{id}/reassign` | `{"to":"Ravi","supervisor":"Meera"}`: moves an assigned or queued case to Ravi. Returns the previous owner and the new assignment | 200 |
| `GET /admin/reviews/{id}/assignments` | The case's full history, oldest first | 200 |
| `GET /admin/assignments/recent?limit=30` | The latest changes across the desk, newest first (at most 200), for the dashboard | 200 |

Asha extends a lease (the name is matched ignoring case), then tries a third time; Ravi tries to approve her case. These responses come from a demo run:

```json
{"id":136,"paymentId":1713,"analystId":1,"analyst":"Asha","startReason":"AUTO","assignedBy":null,
 "assignedAt":"2026-12-09T12:47:36.553736Z","leaseExpiresAt":"2026-12-09T12:49:36.553736Z","extensions":1,
 "lastExtendedAt":"2026-12-09T12:47:36.917012Z","endedAt":null,"endReason":null}
```

```json
{"code":"EXTENSION_LIMIT_REACHED","message":"The lease on payment 1713 was already extended 2 times; it expires at 2026-12-09T12:50:36.553736Z.",
 "details":{"paymentId":1713,"analyst":"Asha","extensions":2,"leaseExpiresAt":"2026-12-09T12:50:36.553736Z"}}
{"code":"NOT_ASSIGNEE","message":"Payment 1713 is assigned to Asha, not Ravi.",
 "details":{"paymentId":1713,"analyst":"Ravi","assignee":"Asha","leaseExpiresAt":"2026-12-09T12:50:36.553736Z"}}
```

**`GET /admin/reviews` changed in M4b.** It moved from the review controller to the desk. The items are still the payment's fields, with `assignment`, `queuePosition`, `deadline`, `overdue`, `waitingSeconds`, `inQueueSince` and `inQueueSeconds` added, and the response gained `asOf`, `assignedCount`, `queuedCount` and `oldestQueuedSeconds`. Its order changed from oldest first to most urgent first.

| Setting | Default | What it does |
|---|---|---|
| `ledgerguard.analysts` | empty | Analysts created at startup if missing |
| `ledgerguard.review.lease` | `15m` | How long an analyst holds a case before it is taken back |
| `ledgerguard.review.default-max-open-cases` | `5` | The cap of an analyst added without one |
| `ledgerguard.review.job-interval` | `1s` | How often the desk job expires leases and assigns queued cases; `0` turns it off |
| `ledgerguard.review.sla` | `2h` | Deadline: time in `REVIEW` plus this |
| `ledgerguard.review.deadline-slot` | `5m` | Deadlines in the same slot count as equally urgent |
| `ledgerguard.review.time-zone` | `Asia/Kolkata` | Where "cleared today" starts at midnight |

**Concurrency.** Several analysts, the desk job and payments arriving all change the desk at once. The rules:
- **Lock order:** analyst rows, then payment rows, then accounts, each in ascending ID order when several are taken. A transaction waits only for a lock ranked above every lock it already holds. A lock taken against that order uses `FOR UPDATE SKIP LOCKED`, which never waits. Every wait therefore points up the order, so no cycle of waits can form, and so no deadlock.
- **Who waits for what:** a decision waits for the decider's row, then the payment, then the accounts. Filling free capacity waits for nothing: both the analyst and the queued case are taken with `SKIP LOCKED`. Going off duty waits for the analyst, then for each of their payments in ascending ID; the new owners are taken with `SKIP LOCKED`. A lease expiry waits for the old owner; the payment and the new owner are skipped if locked. A manual reassignment waits for both analysts in ascending ID, then the payment. An extension waits for the payment only. Creating a payment takes none of these locks.
- **Lock, then read again:** after locking a payment, its status and active assignment are read again in a new statement. Under READ COMMITTED, the statement that took the lock saw a snapshot from before the lock was granted.
- **The database refuses what the code must never do:** a unique index allows one active assignment per payment; a check keeps each analyst's open cases between 0 and their cap (the count is kept by triggers and cannot be set directly); deferred constraint triggers refuse, at commit, an active assignment on a payment that is no longer in `REVIEW` or with an analyst who is off duty; history rows can only be extended (one lease more, at most twice) or ended once, and never deleted.

**Reconciliation** (`GET /admin/reconciliation`) now also reports `reviewDesk`: how many cases are assigned and queued (together, every payment in `REVIEW`), expired leases still waiting for the job, and any problem: a case with two active owners, an active assignment on a payment not in `REVIEW` or with an analyst off duty, an analyst over their cap, or an open-case count that differs from the assignments. `clean` is false if there is any.

## Live dashboard

**http://localhost:8081/dashboard** with the demo (on the app's own port otherwise). One page with no build step, served by the app from `src/main/resources/static/dashboard/`:
- who is deciding: the model, the fallback rules, or the fallback with the breaker open; the model version and thresholds;
- counts: payments, posted, in review, declined by risk and for funds, fallback decisions by reason, payments per second;
- the latest payments as they happen, with band, score, reasons and decider;
- the review desk: on duty, open cases against capacity, assigned, queued and the longest wait in the queue;
- one card per analyst: a duty toggle, open cases against their cap as a meter, cases cleared today, the age of their oldest open case, and a countdown on each of their leases; and a form to add an analyst;
- "My cases": choose who you are acting as, and see their cases with lease countdowns and Approve, Decline and Extend buttons;
- the assignment log: every assignment, hand-over, timeout and decision, newest first;
- the review queue, most urgent first, with each case's analyst or queue position, deadline and wait, a form for a supervisor to reassign a case, and the check that `SUSPENSE` equals the total in review;
- p50 and p99 latency of the risk call and of the whole payment over the last two minutes, as a chart with a table view.

The data comes from `GET /admin/events`, a server-sent event stream: `payments` every 250 ms when there are new ones, `stats` every second, and `reviews` when the desk changes; the page then reloads the desk from `/admin/reviews`, `/admin/analysts`, `/admin/assignments/recent` and the chosen analyst's cases. Countdowns tick in the page on the server's clock (`asOf`). `GET /admin/stats` and `GET /admin/risk` give the same data on request. It follows the system's light or dark mode.

## Benchmark

`bench\run.ps1` measures `POST /payments` over real HTTP against the demo's app, twice: with the risk service up, then killed. It stops the demo's traffic first. `bench/Benchmark.java` is a single-file Java program (`java bench/Benchmark.java --help` lists its options). It runs 16 clients on virtual threads, each sending its next payment as soon as the last one is answered: ₹100 to ₹5,000 from its own sender to one of 50 receivers. It warms up for 5 s, measures for 30 s, then checks reconciliation.

```powershell
.\demo.cmd start -NoTraffic
powershell -NoProfile -ExecutionPolicy Bypass -File bench\run.ps1
```

Results on one Windows 11 laptop (16 logical CPUs, Java 25), with PostgreSQL in Docker Desktop and everything on the same machine ([`bench/results.json`](bench/results.json)):

| Scenario | Payments/s | p50 ms | p95 ms | p99 ms | max ms | Decided by | Non-201 | Reconciliation |
|---|---:|---:|---:|---:|---:|---|---:|---|
| Scoring on | 189.0 | 72.18 | 164.98 | 221.39 | 312.53 | the model: 5,669 of 5,669 | 0 | clean |
| Risk service down | 526.2 | 28.22 | 50.11 | 64.42 | 102.26 | the fallback: 15,784 with the breaker open, 3 trial calls `UNAVAILABLE` | 0 | clean |

The first scoring-on run gave the senders ₹10 crore balances, and the model sent 22% of those everyday payments to review (882 of 3,967, at 132.2 payments/s). The published runs use ₹10 lakh balances to measure the throughput of the normal path; the model allowed all 5,669 scored payments.

What the numbers say:
- **The risk service is the limit with scoring on.** It runs as one uvicorn process, and parsing, features and reason codes hold Python's GIL (the [model card](risk-service/MODEL_CARD.md#latency) shows the same limit). In a repeat of the scoring-on run (195.2 payments/s), the app measured the risk call at p50 16.9 ms and p99 35.4 ms, against 6.9 ms and 18.1 ms at the demo's 20 payments a second. The call stayed well inside its 150 ms deadline: no payment fell back. The risk call accounts for about 17 ms of the 44 ms difference in median latency; the rest was not measured separately.
- **With the risk service down, payments get faster**, because the breaker skips the call. That is the point of the breaker, not a recommendation: those payments were decided by the fallback rules.

These are numbers from one laptop, not a capacity claim; rerun the script on your machine.

## Run the tests

```powershell
.\mvnw test
```

The risk service has its own tests, which need Python 3.14 but neither Docker nor the dataset (setup in [its README](risk-service/README.md#setup)):

```powershell
cd risk-service
.\.venv\Scripts\python.exe -m pytest
```

Docker must be running. The tests start their own throwaway PostgreSQL 18.7 containers with Testcontainers, so they don't use or change the `docker compose` database. The first run downloads Maven, the dependencies and the PostgreSQL image, so it takes a few minutes; later runs take about four minutes, most of it the crash tests.

`RealRiskServiceTest` also needs the risk service's virtual environment, `risk-service\.venv` (see [its setup](risk-service/README.md#setup); the demo creates it too), or a Python with its requirements in `RISK_SERVICE_PYTHON`. Without one, it fails with the setup commands; it never skips. Every other test uses a stub risk service.

After every test, the ledger and desk invariants are checked twice, by the reconciliation service and by independent SQL: every journal entry is balanced, all balances sum to zero, every payment has its idempotency record and exactly the journal entries its status calls for, `SUSPENSE` equals the total in review, and every payment in review has one owner who is on duty and within their cap, or is queued. The tests include:
- every endpoint's normal path and every error case, with the exact HTTP status and error body, each refusal checked to change nothing and to leave its idempotency key unused;
- idempotency: the same key twice, the same key with a different body, a declined payment retried, and 50 threads sending the same key at the same moment (repeated 20 times), with exactly one payment every time;
- the database rules on their own, using raw SQL, including the payment status transitions;
- reconciliation finding deliberately corrupted data;
- concurrency: 200 transfers in both directions between two accounts, an overdraft race, and a stress run of 5,000 random parallel transfers across 10 accounts;
- risk scoring (`RiskScoringTest`): ALLOW, REVIEW and DECLINE with exact balances and journal entries; what the risk service is sent; no lock or transaction held while scoring; a balance that changes during scoring, once and on every attempt;
- fallback (`RiskFallbackTest`, `FallbackRulesTest`): the risk service down, slow, hung, answering 500, invalid JSON, an unknown band and every other invalid answer, each decided by the fallback rules with the reason recorded; each rule at its boundaries;
- the circuit breaker opening and closing (`CircuitBreakerTest` with a fake clock, `CircuitBreakerIntegrationTest` for real);
- review holds (`ReviewTest`): approve and decline by the assigned analyst with exact balances and clean reconciliation, two decisions at once (exactly one wins; another analyst gets 403 or 409), a replay after approval;
- the analyst desk: routing to the least-loaded analyst, ties to the least recently assigned, caps and the shared queue, the queue's order (computed independently in the test), a decision pulling the next case, nobody on duty (`AnalystRoutingTest`); only the assignee decides, by name ignoring case (`AssigneeDecisionTest`); lease timeouts with no return to the same analyst for one lease, a decision exactly at the expiry refused and one microsecond before accepted, extensions (two work, the third is refused, not by another analyst, not after the expiry, not on a queued case), going off duty, manual reassignment and its refusals (`LeaseAndReassignTest`); the desk's database rules on their own, using raw SQL (`DeskDatabaseTest`); reconciliation finding corrupted desk data (`DeskReconciliationTest`);
- desk concurrency (`DeskConcurrencyTest`): 20 fills racing for one queued case, 20 times (exactly one assignment each time); two analysts going off duty at the same moment, each the other's candidate, 30 times (no deadlock, no case lost); and, 3 times, 300 payments sent into `REVIEW` by 32 threads while 6 analysts with a cap of 3 decide, extend, go off and on duty and get reassigned, and the clock jumps past every lease, with a monitor checking the invariants about 230 to 320 times a run (no case with two owners, no analyst over their cap or holding a case while off duty, every case decided exactly once, no 500, no deadlock);
- the real risk service (`RealRiskServiceTest`): ALLOW, REVIEW and DECLINE by the committed model, each recorded score equal to what the service answers for the same facts; then the service killed in the middle of a stream of payments (all still 201, decided by the fallback, the breaker opens) and started again (the model decides again);
- the dashboard's page and its event stream (`DashboardTest`);
- crash tests and database-timeout tests (below).

**Deliberate breaks.** To check that the tests catch what they claim to, four bugs were put in on purpose, one at a time, and every test except the crash tests was run against each. Each was then removed, and the file checked identical to the original.

| Break | Caught by |
|---|---|
| Score after money moves: transfer first, then call the risk service | 26 tests in `RiskScoringTest`, `RiskFallbackTest`, `ReviewTest`, `PaymentTransitionDatabaseTest`, `RealRiskServiceTest`. The database refused the writes too (`payments_band_outcome`) |
| No timeout on the risk call | `RiskFallbackTest`: the slow service recorded as `MODEL` after 1 s; the hung service blocked the payment past 3 s |
| Fallback approves everything | 10 tests in `FallbackRulesTest` and `RiskFallbackTest`: for example a whole-balance payment to a new payee `POSTED` instead of `DECLINED` |
| Approve a review twice: no row lock, no status check | 5 tests in `ReviewTest`: the second decision got 500 instead of 409. The transitions trigger refused it, so money still moved once |

For the analyst desk (M4b), five more bugs were put into `DeskService` the same way, and the desk test classes named below were run against each. Where a database rule stands behind the code, the bug was run twice: first alone, then with that rule also removed from the V5 migration, to check that the tests catch it without the database's help. Both files were then restored and checked byte for byte against copies taken before the first break.

| Break | Alone: the database rule caught it | With the rule removed too |
|---|---|---|
| Take a queued case with no lock on the payment and no second read | `review_assignments_one_active_uq` refused the second owner. `DeskConcurrencyTest`: 20 fills at once threw `DuplicateKeyException`; the stress runs saw `duty 500` | `DeskConcurrencyTest`: 3 assignments for one case instead of 1; the monitor saw "two active owners"; the after-test check found `MULTIPLE_ACTIVE_ASSIGNMENTS` |
| No `SKIP LOCKED` when choosing an analyst | No database rule; PostgreSQL's deadlock detector stepped in | `DeskConcurrencyTest`: two analysts going off duty at once, `deadlock detected` (40P01) in the first round |
| Ignore the cap: when choosing an analyst, filling one analyst, and in a manual reassignment | `analysts_within_cap` refused the extra case: 13 errors and 3 failures in `AnalystRoutingTest`, `LeaseAndReassignTest` and `DeskConcurrencyTest`, for example an analyst coming on duty got 500 | 8 failures: the cap test (the sixth case assigned instead of queued), a reassignment to a full analyst answered 200 instead of 409 `ANALYST_AT_CAP`, the monitor's "over cap", the after-test check's `OVER_CAP` |
| Leases never expire | No database rule | 5 tests in `LeaseAndReassignTest`: no `TIMEOUT` move, and after the lease the case was still with its first analyst. `DeskConcurrencyTest` passed: none of its checks depends on a lease expiring |
| Analysts going off duty keep their cases | The deferred trigger refused the commit: "active assignment 21 is on a payment not in REVIEW or with an analyst off duty" | The off-duty test, run alone: no case moved (expected 4 moves, got 0); two analysts off duty at once still had 3 cases each instead of 0; the after-test check found `ASSIGNED_TO_OFF_DUTY_ANALYST` |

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
- a declined payment stays declined with no money moved;
- a payment held for review (₹1,00,000, held by the fallback rules) is held exactly once, at `KEY_SAVED` and at `COMMITTED`.

Another test sends a second request with the same key while the first is stuck, and gets 503 `RETRY_LATER` after the 5 s lock timeout. `DatabaseTimeoutTest` stops and freezes the database under a running app and measures how fast it reports the problem.

Tests run one at a time, because some assertions count rows across the whole database. To run one test class:

```powershell
.\mvnw test "-Dtest=ConcurrencyTest"
```

CI runs both test suites on every push and every pull request, as two jobs: `test` for the Java app and `risk-service` for the Python service. The `test` job also sets up Python 3.14 and `risk-service/.venv`, for `RealRiskServiceTest`.

## Project layout

```
src/main/java/com/ledgerguard/
  api/                               error format, error codes, strict JSON body reading
  accounts/                          POST /accounts, GET /accounts/{id}, POST /accounts/{id}/fund
  payments/                          POST /payments, GET /payments/{id}, idempotency, scoring before locking,
                                     review holds and the approve and decline endpoints
  analysts/                          the analyst desk: assignment, leases, rebalancing, the desk job, /admin/analysts,
                                     /admin/reviews and the other desk endpoints
  risk/                              the risk service client, response validation, circuit breaker, fallback rules
  ledger/                            accounts, funding, transfers and SUSPENSE moves (LedgerService)
  reconciliation/                    reconciliation check and GET /admin/reconciliation
  live/                              the dashboard's live metrics and event stream (/admin/events, /admin/stats)
src/main/resources/
  application.properties             database, timeouts, port, server address, /health, the risk service settings
  db/migration/                      Flyway migrations (V1 empty; V2 the ledger; V3 payments and idempotency;
                                     V4 risk decisions, SUSPENSE and review holds; V5 analysts and assignments)
  static/dashboard/                  the live dashboard: one HTML page, its CSS and JavaScript
src/test/java/com/ledgerguard/       tests, run against Testcontainers PostgreSQL and a stub risk service
  analysts/                          the desk's tests: routing, leases, decisions, database rules, concurrency
  crash/                             crash and database-timeout tests, run against the app as a separate process
  RealRiskServiceTest.java           the app against the real risk service, started as a separate process
risk-service/                        the fraud model and the Python risk service (M3)
  risk_service/                      features, training, evaluation, the FastAPI service
  models/                            the trained model, its thresholds and golden examples
  reports/                           generated results, data analysis, charts, latency
  tests/                             pytest; runs without the dataset
  MODEL_CARD.md                      what the model is, how it was measured, its limitations
demo.cmd, demo/                      the one-command Windows demo (demo.ps1), the traffic generator (traffic.py) and the
                                     simulated analysts (analysts.py)
bench/                               the benchmark (Benchmark.java, run.ps1) and its results
docker-compose.yml                   local PostgreSQL for running the app
.github/workflows/ci.yml             CI: both test suites on every push and pull request
```

## Roadmap

| Milestone | Scope |
|---|---|
| M0 | Skeleton: Spring Boot, PostgreSQL, Flyway, `/health`, Testcontainers, CI |
| M1 | Ledger core: double-entry accounts and postings, safe concurrent transfers, reconciliation |
| M2 | Payments API: idempotency keys, crash and retry safety |
| M3 | Fraud model: Python service trained on PaySim, measured by precision, recall and PR-AUC |
| M4 | Real-time scoring: fallback rules when the risk service is down, review queue, live dashboard |
| **M4b (current)** | Analyst desk: cases pushed to analysts within caps, a shared queue by deadline and risk, leases with extensions, rebalancing on decisions, timeouts, duty changes and by a supervisor |
| M5 | Release v1.0.0: architecture docs, benchmarks, demo |
