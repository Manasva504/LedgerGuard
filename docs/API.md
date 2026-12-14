# LedgerGuard API reference

Every endpoint of the app, with its errors and examples. For why it works this way, see [DESIGN.md](DESIGN.md); for running it, [DEMO.md](DEMO.md).

The app listens on `127.0.0.1` only, and **nothing has authentication**: not the payments API, not the admin-style endpoints, not the dashboard. That is safe only because nothing outside this machine can reach it ([known limitations](../README.md#known-limitations)).

JSON in and out, with camelCase field names. Money is always a whole number of paise (₹1 = 100 paise). Timestamps are ISO-8601 in UTC. The examples use PowerShell's `Invoke-RestMethod`, which throws on HTTP errors; use `curl.exe -i` to see error responses. The app's port is 8080 by default, and 8081 in the demo.

## Contents

- [Endpoints](#endpoints)
- [Payments](#payments)
- [Errors](#errors)
- [Idempotency keys](#idempotency-keys)
- [Risk decisions](#risk-decisions)
- [Review decisions](#review-decisions)
- [Analyst desk](#analyst-desk)
- [Reconciliation](#reconciliation)
- [Health and version](#health-and-version)
- [Dashboard data](#dashboard-data)

## Endpoints

| Method and path | What it does | Success |
|---|---|---|
| `POST /accounts` | Creates a customer account with a balance of zero | 201 |
| `GET /accounts/{id}` | Reads an account, including the SYSTEM account `FUNDING` | 200 |
| `POST /accounts/{id}/fund` | Admin-style: creates test money in a customer account from `FUNDING` | 200 |
| `POST /payments` | Pays from one customer account to another. The `Idempotency-Key` header is required. | 201 |
| `GET /payments/{id}` | Reads a payment, with its current status | 200 |
| `GET /admin/reviews` | Admin-style: the payments held for review, most urgent first, with their analysts ([review holds](#review-decisions)) | 200 |
| `POST /admin/reviews/{id}/approve`, `/decline` | Admin-style: the assigned analyst's decision on a held payment | 200 |
| `/admin/analysts`, `/admin/reviews/{id}/extend`, `/reassign`, `/assignments`, `/admin/assignments/recent` | Admin-style: the [analyst desk](#analyst-desk): analysts, duty, leases, reassignment, history | 200, 201 |
| `GET /admin/stats`, `/admin/risk`, `/admin/events` | Admin-style: the [live dashboard](#dashboard-data)'s data | 200 |
| `GET /admin/reconciliation` | Admin-style: recomputes the ledger and reports any mismatch ([reconciliation](#reconciliation)) | 200 |
| `GET /health`, `GET /info` | Health with the database check; the app's name and version ([health and version](#health-and-version)) | 200 or 503 |

## Payments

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
- `REVIEW`: the money left the sender and waits in `SUSPENSE` until an analyst decides; `review` is set ([review holds](#review-decisions)).
- `DECLINED`: no money moved; `declineReason` says why: `INSUFFICIENT_FUNDS`, `RISK_DECLINED` (the risk decision) or `REVIEW_DECLINED` (an analyst declined it; the held money went back).

A declined or held payment is still a payment: it is stored and returned with HTTP 201, and clients must read `status`. `risk` records who decided and why ([risk decisions](#risk-decisions)); it is null only for `INSUFFICIENT_FUNDS`, which is decided before scoring.

The amount must be from 1 paisa to 10¹² paise (₹1,000 crore). The same cap applies to funding. It keeps the `FUNDING` account's ever-falling balance millions of operations away from overflowing.

## Errors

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

## Idempotency keys

`POST /payments` requires an `Idempotency-Key` header: a value of your choice, 16 to 64 characters from `A-Z a-z 0-9 _ -`, such as a UUID. Keys are case-sensitive. Send the same key again whenever you are unsure whether a payment went through, for example after a timeout or a dropped connection.

- **Same key, same request:** you get the stored response, with the same status and byte-identical body, plus the header `Idempotent-Replayed: true`. No second payment is made. "Same request" means the same values; whitespace and field order don't matter.
- **Same key, different request:** 409 `IDEMPOTENCY_KEY_REUSED`, and nothing changes.
- **A declined payment is stored too.** Retrying its key returns the same decline, even if the account has been funded since. To try again, use a new key.
- **A key is used up only when a payment is created.** Requests refused with 400, 415, 422 or 503 store nothing, so you can fix the request and send it with the same key.
- **Two requests with the same key at the same moment:** the second waits until the first has finished, then gets its stored response. If it waits more than 5 s, it gets 503 `RETRY_LATER` and nothing changes.

**How it works.** The risk service is called first, with no transaction open ([D11](DESIGN.md#d11-score-before-locking-then-check-under-the-lock)). Then everything that writes happens in **one database transaction** (D5):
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

## Risk decisions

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

## Review decisions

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

How cases are assigned, queued, leased and moved is in [DESIGN.md](DESIGN.md#d14-push-assignment-with-rebalancing). The endpoints:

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

## Reconciliation

Each account keeps a cached balance, updated in the same transaction as its postings ([D10](DESIGN.md#d10-cached-balances-checked-by-reconciliation)). `GET /admin/reconciliation` recomputes every balance from the postings and reports:
- accounts whose cached balance differs from the sum of their postings;
- unbalanced journal entries;
- negative customer balances;
- a total that is not zero;
- payments without their idempotency record, and payments whose journal entries do not move exactly the payment's amount along its path: sender to receiver for POSTED; sender to SUSPENSE for a hold, then SUSPENSE to the receiver or back to the sender after the review;
- a SUSPENSE balance that differs from the total of the payments in `REVIEW`;
- on the analyst desk (`reviewDesk`): how many cases are assigned and queued (together, every payment in `REVIEW`), expired leases still waiting for the job, and any problem: a case with two active owners, an active assignment on a payment not in `REVIEW` or with an analyst off duty, an analyst over their cap, or an open-case count that differs from the assignments.

`clean` is false if there is any problem. It runs in one read-only REPEATABLE READ transaction and never changes anything.

```powershell
curl.exe http://localhost:8080/admin/reconciliation
```

From the demo, on 2026-12-13, with 36 payments in review (formatted):

```json
{
  "checkedAt": "2026-12-13T06:18:52.639717600Z",
  "clean": true,
  "accountsChecked": 2648,
  "journalEntriesChecked": 25552,
  "paymentsChecked": 24237,
  "totalBalancePaise": 0,
  "balanceMismatches": [],
  "unbalancedEntries": [],
  "negativeCustomerAccounts": [],
  "paymentProblems": [],
  "suspenseBalancePaise": 143856000,
  "reviewCount": 36,
  "reviewTotalPaise": 143856000,
  "reviewDesk": {"assignedCount": 20, "queuedCount": 16, "expiredLeasesWaiting": 0, "problems": []}
}
```

The endpoint always returns HTTP 200; `"clean": false` signals a problem.

## Health and version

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

`GET /info` gives the app's name and version. Maven fills the version in from `pom.xml` at build time, and the dashboard's footer shows it:

```powershell
curl.exe http://localhost:8080/info
```

```json
{"app":{"name":"LedgerGuard","version":"1.0.0"}}
```

## Dashboard data

The [dashboard](DEMO.md#the-dashboard) gets its data from `GET /admin/events`, a server-sent event stream: `payments` every 250 ms when there are new ones, `stats` every second, and `reviews` when the desk changes; the page then reloads the desk from `/admin/reviews`, `/admin/analysts`, `/admin/assignments/recent` and the chosen analyst's cases. Countdowns tick in the page on the server's clock (`asOf`). `GET /admin/stats` and `GET /admin/risk` give the same data on request.

