# LedgerGuard design

Why LedgerGuard is built the way it is. Each decision has an ID that the code and migrations cite (for example `-- D3` in `V2__ledger_core.sql`). D1 to D10 were made for the ledger, payments and fraud model (M1 to M3). D11 to D18 were made for live scoring and the analyst desk (M4, M4b).

For every decision: **what** was decided, **why**, the **alternatives not taken** and the reason against each, and the **trade-off** accepted. The API that results is in [API.md](API.md), and how all of it is tested is in [TESTING.md](TESTING.md).

## Contents

- [The system in one picture](#the-system-in-one-picture)
- [One payment, step by step](#one-payment-step-by-step)
- [Money per path](#money-per-path)
- [Lock order](#lock-order)
- Ledger: [D1](#d1-money-is-a-whole-number-of-paise) · [D2](#d2-inr-only-with-a-currency-column) · [D3](#d3-double-entry-every-journal-entry-sums-to-zero) · [D4](#d4-lock-both-accounts-in-ascending-id-order) · [D10](#d10-cached-balances-checked-by-reconciliation)
- Payments: [D5](#d5-payment-ledger-entry-and-idempotency-record-in-one-transaction) · [D6](#d6-decide-before-money-moves)
- Fraud model: [D7](#d7-never-fail-a-payment-because-of-the-risk-service) · [D8](#d8-risk-thresholds-and-review-holds-in-suspense) · [D9](#d9-the-model-runs-as-a-separate-python-service)
- Live scoring (M4): [D11](#d11-score-before-locking-then-check-under-the-lock) · [D12](#d12-one-150-ms-deadline-strict-validation-and-a-circuit-breaker) · [D13](#d13-the-fallback-rules-fallback-v1)
- Analyst desk (M4b): [D14](#d14-push-assignment-with-rebalancing) · [D15](#d15-the-queue-is-ordered-by-deadline-slot-then-risk) · [D16](#d16-leases-with-bounded-extensions) · [D17](#d17-one-lock-order-and-skip-locked-against-it) · [D18](#d18-append-only-history-and-the-database-as-the-last-line)
- [Smaller decisions](#smaller-decisions)

## The system in one picture

```mermaid
flowchart LR
  subgraph lg["LedgerGuard app: Java 25, Spring Boot"]
    payments["Payments and idempotency"] --> riskclient["Risk client<br/>150 ms deadline, circuit breaker,<br/>fallback-v1 rules"]
    payments --> ledger["Double-entry ledger<br/>FUNDING, SUSPENSE"]
    payments --> desk["Analyst desk<br/>routing, leases, desk job"]
    recon["Reconciliation"]
  end
  traffic["Traffic generator<br/>demo/traffic.py"] -->|POST /payments| payments
  analysts["Analysts and a supervisor<br/>demo/analysts.py or the dashboard"] -->|approve, decline, extend, reassign| desk
  browser["Dashboard in a browser<br/>/dashboard"] -->|desk API, server-sent events back| lg
  riskclient -->|POST /score| risk["Risk service: Python, FastAPI<br/>XGBoost trained on PaySim"]
  lg -->|JDBC| db[("PostgreSQL 18<br/>ledger, payments, desk")]
```

One app, one database, one risk service. The app listens on port 8080 by default and on 8081 in the demo. The risk service listens on 8090; the demo uses the next free port from 8091 to 8099 when 8090 is taken.

## One payment, step by step

```mermaid
sequenceDiagram
  participant C as Client
  participant A as LedgerGuard
  participant R as Risk service
  participant D as PostgreSQL
  C->>A: POST /payments (Idempotency-Key)
  A->>D: stored response for this key? (no lock)
  alt already answered
    A-->>C: stored response, Idempotent-Replayed: true
  end
  A->>D: read balances, receiver's history, hour (no lock)
  A->>R: POST /score (no transaction open, 150 ms deadline)
  R-->>A: score, band, reason codes
  Note over A: on timeout, error, invalid answer or open breaker:<br/>fallback-v1 decides instead (D7)
  A->>D: BEGIN, lock the key, lock the accounts in ascending ID order
  A->>D: funds check, scored balance and hour still current? (else roll back and score again)
  A->>D: journal entry, payment, idempotency record, COMMIT
  A-->>C: 201 POSTED, REVIEW or DECLINED
  A->>D: if REVIEW, a new transaction: assign to an analyst or queue it
```

## Money per path

Every movement of money is one journal entry of two postings that sum to zero. The amount is the payment's amount in every row.

| Path | Payment status | Journal entry (`kind`) | Postings | SUSPENSE | What reconciliation and the database check |
|---|---|---|---|---|---|
| Funding (admin) | none | `FUNDING` | `FUNDING` −, customer + | unchanged | the entry is balanced; customer balance never negative |
| Model or fallback ALLOW | `POSTED` | `TRANSFER` | sender −, receiver + | unchanged | `journalEntryId` moves exactly this amount from sender to receiver |
| Insufficient funds | `DECLINED`, `INSUFFICIENT_FUNDS` | none | none | unchanged | no entry; not scored, so `risk` is null |
| Model or fallback DECLINE | `DECLINED`, `RISK_DECLINED` | none | none | unchanged | no entry; band DECLINE allows only this outcome |
| Model or fallback REVIEW | `REVIEW` | `REVIEW_HOLD` | sender −, SUSPENSE + | + amount | `holdEntryId` moves the amount from sender to SUSPENSE |
| Analyst approves | `REVIEW` → `POSTED` | `REVIEW_RELEASE` | SUSPENSE −, receiver + | − amount | release entry matches; the hold stays |
| Analyst declines | `REVIEW` → `DECLINED`, `REVIEW_DECLINED` | `REVIEW_RETURN` | SUSPENSE −, sender + | − amount | return entry matches; the hold stays |

Two totals always hold, and reconciliation reports any break: the sum of every balance is exactly zero (`FUNDING` is minus all customer money), and SUSPENSE equals the total of the payments in `REVIEW`.

## Lock order

Every transaction takes row locks in this order. A transaction waits only for a lock ranked above every lock it already holds. A lock taken against the order uses `FOR UPDATE SKIP LOCKED`, which never waits. So every wait points up the order, no cycle of waits can form, and no deadlock is possible ([D17](#d17-one-lock-order-and-skip-locked-against-it)). Every wait is bounded by a 5 s `lock_timeout`, answered as 503 `RETRY_LATER` with nothing changed.

| Rank | Resource | How it is locked | Taken by |
|---:|---|---|---|
| 1 | Idempotency key | `pg_advisory_xact_lock(hashtextextended(key, 0))` | payment creation only |
| 2 | Analyst rows | `FOR UPDATE`, ascending ID; `SKIP LOCKED` when choosing an analyst to give a case to | decision (the decider), off duty, lease expiry (the old owner), manual reassignment (both, ascending), fill for one analyst |
| 3 | Payment rows | `FOR UPDATE`, ascending ID; `SKIP LOCKED` when taking a queued case or an expired lease | decision, extension, off duty (each of the analyst's cases), reassignment, fill |
| 4 | Account rows | `SELECT ... FOR UPDATE`, ascending ID, SUSPENSE included when it moves money (D4) | transfer, funding, payment creation, review approve and decline |

| Operation | Waits for | Takes without waiting (`SKIP LOCKED`) |
|---|---|---|
| Create a payment | key, then the accounts | nothing; routing to the desk happens after the commit, in its own transaction |
| Decide a review | the decider's analyst row, the payment, the accounts | nothing; after the commit, "fill one analyst" for the decider, in its own transaction |
| Fill free capacity (desk job) | nothing | an analyst with room and a queued case |
| Fill one analyst (on duty, added) | that analyst | queued cases |
| Go off duty | the analyst, then each of their payments, ascending | the new owners |
| Expire a lease (desk job) | the old owner | the payment and the new owner |
| Reassign manually | both analysts, ascending, then the payment | nothing |
| Extend a lease | the payment | nothing |

After locking a payment, its status and active assignment are read again in a new statement. Under READ COMMITTED, the statement that took the lock judged them with a snapshot from before the lock was granted.

## The decisions

### D1. Money is a whole number of paise

- **Decision.** Every amount is a `BIGINT` number of paise (₹1 = 100 paise), in the database, the Java code and the JSON. A payment or funding is from 1 paisa to 10¹² paise (₹1,000 crore). JSON amounts must be plain integers: a decimal or a quoted number is refused.
- **Why.** Integer arithmetic is exact. Sums, comparisons and the zero-total check never round.
- **Alternatives not taken.** `double`, which cannot represent most decimal amounts exactly. `NUMERIC`/`BigDecimal`, which is exact but slower and makes every comparison a method call; paise is already the smallest unit INR uses.
- **Trade-off.** One fixed scale: a currency with three minor digits, or fractions of a paisa (interest, FX), would need a different scale. The 10¹² cap keeps the ever-falling `FUNDING` balance millions of operations away from overflowing a `BIGINT`.

### D2. INR only, with a currency column

- **Decision.** Accounts have a `currency` column, constrained to `'INR'`.
- **Why.** One currency keeps the ledger simple, and the column means adding a second needs a migration that relaxes a check, not a new column on a table full of data.
- **Alternatives not taken.** No column at all (a costlier migration later). Multi-currency now (FX rates, per-currency `FUNDING` accounts and totals: none of it needed by anything in v1).
- **Trade-off.** A transfer between currencies is impossible; the API returns `"currency":"INR"` on every account and payment.

### D3. Double entry: every journal entry sums to zero

- **Decision.** Every movement of money is one journal entry with at least two postings that sum to zero. A posting's amount is signed: positive increases the account's balance. Money enters only from the `FUNDING` system account, so the sum of every balance is always exactly zero.
- **Why.** Money cannot appear or vanish: every paisa that leaves one account arrives in another, and the books can be checked by addition.
- **Alternatives not taken.** One row per transfer with `from`, `to` and `amount` (simpler, but a bug that updates one side only leaves nothing to check it against). Balances only, with no postings (no history, nothing to reconcile).
- **Trade-off.** Two postings and an entry per movement, and a deferred constraint trigger that checks each entry at `COMMIT` (at least two postings, sum zero, no zero-amount posting, one posting per account per entry).

### D4. Lock both accounts in ascending ID order

- **Decision.** A transfer locks both accounts with `SELECT ... FOR UPDATE`, always the lower account ID first, then checks the balance on the locked row and updates it relatively (`balance_paise = balance_paise + :delta`).
- **Why.** The row lock prevents lost updates and overdrafts: two transfers from one account cannot both read the same balance. The fixed order prevents deadlocks: transfers A→B and B→A both lock the lower ID first, so one waits for the other instead of each holding what the other needs.
- **Alternatives not taken.** Optimistic locking with a version column (retries under contention, and a hot account would retry constantly). `SERIALIZABLE` isolation (correct, but every conflict is a retry the caller must handle). Locking in request order (deadlocks: the deliberate break [M1-B1](TESTING.md#m1-ledger) shows them).
- **Trade-off.** Payments on the same account queue behind each other; one hot account is a serial bottleneck. Waits are bounded by a 5 s lock timeout.

### D5. Payment, ledger entry and idempotency record in one transaction

- **Decision.** One database transaction writes the journal entry, the payment and the idempotency record (the key, a SHA-256 hash of the request's values and the exact response body). A transaction-scoped advisory lock on the key makes concurrent requests with the same key run one after another. A deferred trigger refuses to commit a payment without its idempotency record.
- **Why.** A crash can only leave all three or none. A client that retries after a timeout either replays the stored response or starts fresh; money never moves twice, and a payment is never lost with its key.
- **Alternatives not taken.** Saving the key in its own transaction, before or after the payment (a crash between the two either loses the key, and the retry pays twice, or stores a key with no payment; [M2-B2](TESTING.md#m2-payments-and-idempotency) shows the double payment). A unique key on the payment alone, with no stored response (a retry could not get the original answer back, for example a decline).
- **Trade-off.** The key lock serializes same-key requests (a second one waits up to 5 s, then gets 503). Keys and responses are stored forever ([known limitations](../README.md#known-limitations)).

### D6. Decide before money moves

- **Decision.** A payment is decided (POSTED, REVIEW or DECLINED) before any money moves, and the model may only use facts known at that moment: the amount, both balances, the local hour and how many payments the receiver has received. A declined payment is stored and returned with HTTP 201, like any other.
- **Why.** Undoing a payment is a second movement of money that can fail or be disputed; not making it cannot. Features computed from the payment's own effects (for example the receiver's balance after it) would leak the answer in training and be unavailable at serving time.
- **Alternatives not taken.** Post first, then score and reverse (the receiver may already have spent the money, and every reversal is a new entry). Scoring asynchronously after the payment (fraud is detected after the money is gone). Using PaySim's after-payment columns as features (they give the label away; see the [model card](../risk-service/MODEL_CARD.md#columns-not-used-and-why)).
- **Trade-off.** Scoring is on the payment's critical path, so its latency and failures matter (D7, D11, D12).

### D7. Never fail a payment because of the risk service

- **Decision.** If the risk service is down, slow, answers an HTTP error or anything invalid, or the circuit breaker is open, the payment is decided by LedgerGuard's own fallback rules ([D13](#d13-the-fallback-rules-fallback-v1)): small payments by simple rules, large ones to review. Every payment records who decided it (`MODEL` or `FALLBACK`) and why (`fallbackReason`: `TIMEOUT`, `UNAVAILABLE`, `HTTP_ERROR`, `INVALID_RESPONSE`, `CIRCUIT_OPEN` or `CONTENDED`).
- **Why.** The ledger is the system of record; the model is an input. An outage of a non-critical dependency must not become an outage of payments.
- **Alternatives not taken.** Failing closed (decline everything while the model is down: every customer pays for the outage). Failing open (approve everything: fraud gets through exactly when nobody is watching). Queueing payments until the model returns (unbounded latency, and the queue itself becomes a failure mode).
- **Trade-off.** While the model is down, decisions are coarser: more payments go to review, and the desk can fall behind (the demo shows the queue growing during an outage, [DEMO.md](DEMO.md#a-run-on-2026-12-13)). The rules are a policy someone has to own and keep in step with the model.

### D8. Risk thresholds, and review holds in SUSPENSE

- **Decision.** The model's score maps to three bands, with thresholds chosen on validation days only: DECLINE at score ≥ 0.9940, chosen for at least 99% precision; REVIEW from 0.0010, sized to about 1% of payments; ALLOW below. A REVIEW payment's money moves at once from the sender to a `SUSPENSE` system account (`REVIEW_HOLD`). An analyst then approves (`REVIEW_RELEASE`: SUSPENSE to the receiver) or declines (`REVIEW_RETURN`: SUSPENSE back to the sender). Each step is a balanced journal entry.
- **Why.** Declines must be rare and right, because a wrong decline blocks an honest customer. Review is the safety valve, sized to what people can work through. Holding the money in SUSPENSE means the sender cannot spend it twice while the case is open, and the books show exactly what is held: SUSPENSE equals the total in review.
- **Alternatives not taken.** Two bands only, allow or decline (every borderline case is a forced error). Keeping the money in the sender's account with a "pending" flag (the sender could spend it before the decision, and the ledger would no longer say where the money is).
- **Trade-off.** The sender's money is unavailable until an analyst decides, which makes desk throughput a customer-facing number (D14 to D16). On the model's test days, it declined all 534 frauds and no genuine payment, and sent 0.69% of payments to review ([model card](../risk-service/MODEL_CARD.md#thresholds-and-trade-offs-d8)). That reflects PaySim's simulated fraud, which is almost separable.

### D9. The model runs as a separate Python service

- **Decision.** The fraud model is served by its own FastAPI service (`risk-service/`, `POST /score`), not loaded into the Java app.
- **Why.** The same Python code and feature definitions are used for training and serving, so the two cannot drift apart. It also creates a real failure mode (the service down or slow) that D7 must handle, and the demo and the tests exercise it for real.
- **Alternatives not taken.** Exporting the model to run inside the JVM (ONNX or a Java XGBoost binding: one process and no network hop, but the features would be written twice, in two languages). A hosted model endpoint (a network dependency and a cost for a portfolio project).
- **Trade-off.** A few milliseconds per payment (the dashboard showed the risk call at p50 6 to 7 ms during the demo, at 20 payments a second), one more process to run, and a throughput ceiling: one uvicorn process holds Python's GIL while it parses, builds features and computes reason codes ([benchmark](DEMO.md#benchmark)).

### D10. Cached balances, checked by reconciliation

- **Decision.** Each account keeps a cached `balance_paise`, updated in the same transaction as its postings. A read-only reconciliation (`GET /admin/reconciliation`, one REPEATABLE READ snapshot) recomputes every balance from the postings and reports any difference, along with unbalanced entries, negative customer balances, a non-zero total, payments whose entries do not match their status, SUSPENSE not equal to the total in review, and desk inconsistencies. It never changes anything.
- **Why.** Reading a balance is a primary-key lookup, not a sum over every posting. The postings stay the source of truth, and reconciliation proves the cache agrees with them.
- **Alternatives not taken.** Summing postings on every read (correct by construction, but slower as history grows, and the funds check would sum under a lock). A materialized view (refresh timing makes it stale exactly when it matters). A reconciliation that "fixes" mismatches (it would hide the bug that caused them).
- **Trade-off.** Two copies of the truth that must agree. Every write path must update both, and the tests run reconciliation, plus independent SQL, after every test.

### D11. Score before locking, then check under the lock

- **Decision.** The risk service is called with no lock held and no transaction open. The facts are read without locks, scored, and then, inside the payment's transaction, after the accounts are locked, the sender's locked balance and the current hour are compared with the ones that were scored. If either changed, the transaction rolls back and the payment is scored again. On the third attempt, the fallback rules decide under the lock, on the locked values (`CONTENDED`).
- **Why.** An HTTP call inside a transaction holds row locks and a pooled connection for as long as the risk service takes. A slow risk service would then stall every payment touching those accounts, and could exhaust the connection pool. The version check keeps the guarantee that the model scored the balance the payment is actually made with: without it, two payments from one sender at the same moment could each be scored against the full balance.
- **Alternatives not taken.** Scoring inside the transaction (simple and always current, but locks and connections are held across a network call). Scoring outside with no re-check (a race lets a payment that empties the account be scored as if it did not). Re-checking the receiver too (any state the receiver can reach during the call it could have reached before it, so racing it gives a sender nothing).
- **Trade-off.** Only a payment racing others from the same sender pays for a second call, and at worst a contended sender's payment is decided by the fallback rules.

### D12. One 150 ms deadline, strict validation and a circuit breaker

- **Decision.** The whole risk call, connecting included, has one deadline of 150 ms. The answer must be exactly a valid score: the four fields and no others, a score from 0 to 1, a known band, at most 3 known reason codes, a well-formed model version, at most 8 KiB. After 5 failed calls in a row the circuit breaker opens for 10 s, then lets one payment's call through as a trial; only a successful call closes it.
- **Why.** M3 measured the service at p99 23.9 ms with 8 clients at once (max 66.4 ms); 150 ms is about 6 times that p99 and over twice the worst observed, yet bounds what a hung service adds to a payment. Connecting must be inside the deadline: on Windows, a refused connection to localhost has taken about 2 s. Strict validation means a contract drift between the two services shows up as fallback decisions, not as silently wrong ones. The breaker means a dead service costs at most 150 ms on 5 payments, then on 1 payment every 10 s.
- **Alternatives not taken.** Separate connect and read timeouts (their sum is the real deadline, and it is easy to get wrong). Retries (a retry inside a 150 ms budget mostly doubles the load on a struggling service). Lenient parsing (a renamed field would pass as a default value).
- **Trade-off.** A brief stall in the risk service sends a burst of payments to the fallback. In the [2026-12-13 demo run](DEMO.md#a-run-on-2026-12-13), the risk service stalled once without being stopped: 8 calls timed out together, the breaker opened for 10 s, and 190 payments were decided by the fallback (`CIRCUIT_OPEN`), with no failed payment. With no payments, the breaker stays open after the service is back, because only a real call closes it.

### D13. The fallback rules, fallback-v1

- **Decision.** First match wins:

  | Rule | Band | Reason code |
  |---|---|---|
  | Amount at least ₹1,00,000 | REVIEW | `LARGE_AMOUNT` |
  | The whole balance, to an account never paid before | DECLINE | `EMPTIES_ACCOUNT_TO_NEW_PAYEE` |
  | At least 90% of the balance | REVIEW | `MOST_OF_BALANCE` |
  | Anything else | ALLOW | none |

- **Why.** Large payments go to a person: ₹1 lakh is the per-transaction cap for person-to-person UPI payments, so a P2P payment above it is already unusual. The decline rule targets PaySim's main fraud pattern: the one-line rule "decline when the amount equals the source balance" alone catches 96.6% of the test days' fraud, at 100% precision ([model card](../risk-service/MODEL_CARD.md)). The 90% rule is gentler than the model, which declines every whole-balance payment: a person decides. The rules are a pure function of the facts, so they are tested at every boundary.
- **Alternatives not taken.** A copy of the model in Java (that is D9's alternative). Allow everything below a limit and review the rest (more review load). Decline everything above a limit (honest large payments blocked during every outage).
- **Trade-off.** Coarser than the model. During an outage, every payment of ₹1,00,000 or more goes to review (6% of the demo's traffic), more than the demo's five analysts clear, so the shared queue grows until the model is back.

### D14. Push assignment with rebalancing

- **Decision.** Every payment in REVIEW belongs to one analyst or waits in a shared queue. A new case goes to the on-duty analyst with the fewest open cases who is under their cap (default 5); a tie goes to the one assigned least recently. Cases move again when something changes: a decision pulls the most urgent queued case to the decider (`AUTO`), a lease running out hands the case on (`TIMEOUT`), going off duty hands each case to the least-loaded other analyst (`OFF_DUTY`), and a supervisor can move a case (`MANUAL`, with their name recorded). The case is routed after the payment commits, in a transaction of its own; if routing fails, the payment stands and the case waits for the desk job, which runs every second.
- **Why.** Analysts do not choose their cases, so no case is cherry-picked or left behind, and the load stays even. Routing after the commit keeps the payment's transaction short and independent of the desk: a desk problem can never fail or delay a payment.
- **Alternatives not taken.** Pull (analysts take from a shared list: simple, but the easy cases go first and two analysts can open the same case). Push without rebalancing (an analyst going on a break or off duty strands their cases). Routing inside the payment's transaction (the payment would wait for analyst row locks).
- **Trade-off.** A desk job and more moving parts. Between the payment's commit and the routing, a case is briefly queued even if an analyst has room.

### D15. The queue is ordered by deadline slot, then risk

- **Decision.** Every case has a deadline: the time it entered REVIEW plus the SLA (default 2 h). Deadlines are compared in slots (default 5 min), so cases due in the same slot count as equally urgent. Within a slot, cases decided by the fallback rules (which have no score) come first, then the higher risk score, the larger amount and the older payment.
- **Why.** With one SLA for every case, comparing exact deadlines would just be first come, first served. Slots keep the deadline in charge, so nothing waits forever, while letting risk decide among cases that are equally urgent. Fallback cases come first because no model has looked at them.
- **Alternatives not taken.** First come, first served (risk ignored). Risk only (a low-risk case could wait forever).
- **Trade-off.** Within a slot, a lower-risk older case waits behind a higher-risk newer one.

### D16. Leases with bounded extensions

- **Decision.** An assignment lasts one lease (default 15 min; 60 s in the demo). The assignee can extend a running lease by one more lease, at most twice per assignment, and only before it expires. When it expires undecided, the desk job ends it (`TIMEOUT`) and hands the case to someone else with room, or to the queue; it does not go back to the same analyst for one lease period. A decision at or after the expiry is refused with 409 `LEASE_EXPIRED`.
- **Why.** An analyst who walks away must not hold a customer's money indefinitely. Extensions cover a genuinely hard case without letting one person sit on it forever. The cooldown stops a case from bouncing straight back to the analyst who let it lapse.
- **Alternatives not taken.** No leases (cases of absent analysts stall until someone notices). Unlimited extensions (the same, with extra steps). Letting a late decision through (the case may already be with someone else).
- **Trade-off.** An analyst can lose a case they were about to decide, and must extend on time.

### D17. One lock order, and SKIP LOCKED against it

- **Decision.** All desk and payment work takes locks in one order: the idempotency key, analyst rows, payment rows, accounts, each in ascending ID ([lock order](#lock-order)). A transaction waits only for a lock ranked above every lock it holds; a lock it needs against the order is taken with `FOR UPDATE SKIP LOCKED`, which never waits, and a skipped candidate is simply passed over. After locking a payment, its status and assignment are read again in a new statement.
- **Why.** Several analysts, the desk job and arriving payments all change the desk at once. With every wait pointing up a single order, no cycle of waits can form, so deadlocks are impossible by construction rather than retried after PostgreSQL detects them. The second read is needed because under READ COMMITTED the statement that took the lock judged the row with an older snapshot.
- **Alternatives not taken.** Letting PostgreSQL detect deadlocks and retrying (works, but turns a design bug into latency and log noise; the deliberate break without SKIP LOCKED produced `deadlock detected` in the first round). One global desk lock (correct and simple, but serializes every analyst). `SERIALIZABLE` (retries everywhere).
- **Trade-off.** Code that needs a lock against the order must cope with "skipped": the desk job leaves a busy case for its next run, one second later.

### D18. Append-only history, and the database as the last line

- **Decision.** Journal entries, postings, payments, idempotency records and analyst assignments are never deleted. A mistake is corrected by a new, reversing entry. A payment changes only once, from REVIEW to POSTED or DECLINED. An assignment can only be extended (at most twice) or ended (once). The database enforces this and every other rule the code relies on, with checks, unique indexes and triggers, several of them deferred to `COMMIT`: balanced entries, non-negative customer balances, a payment's entries matching its status, each band matching its outcome, one active owner per case, an analyst within their cap, no active case on a payment no longer in review or with an analyst off duty.
- **Why.** History is the audit trail, and an audit trail that can be edited proves nothing. The database rules mean a bug in the code, or a manual SQL session, is refused instead of corrupting the books. The deliberate breaks in [TESTING.md](TESTING.md#deliberate-breaks) show several of these rules stopping real bugs.
- **Alternatives not taken.** Enforcing the rules in Java only (one bug, or one `psql` session, away from corrupt data). Soft deletes (still edits the history).
- **Trade-off.** Storage grows forever, and logic lives in two places, Java and SQL. The tests check the database rules on their own, with raw SQL.

## Smaller decisions

- **The app listens on 127.0.0.1 only.** Nothing has authentication yet, so nothing outside the machine can reach it. The database port in `docker-compose.yml` is bound the same way.
- **Fast database timeouts.** When the database goes away, `/health` reports DOWN and API requests answer 503 `DATABASE_UNAVAILABLE` within about 3 s instead of the connection pool's default 30. The tests measured about 3 s with the database stopped and about 4 s with it frozen (`docker pause`).

  | Setting | Value | Covers |
  |---|---|---|
  | `hikari.connection-timeout` | 3 s | The longest any request waits for a database connection |
  | `hikari.validation-timeout` | 2 s | Checking that a pooled connection still works |
  | driver `connectTimeout` | 2 s | Opening a TCP connection to a database host that is down |
  | driver `loginTimeout` | 3 s | A database that accepts the connection but never answers |
  | driver `socketTimeout` | 10 s | Safety net: a query on an already-open connection when the database hangs |

- **One error format.** Every error, including an unknown route, has the shape `{"code","message","details"}`, with a stable `code` per case ([API.md](API.md#errors)). A 500 never contains internal details.
- **Strict JSON.** Duplicate fields, unknown fields, trailing content, decimal or quoted amounts are refused, so a malformed amount can never be read as a different amount.
- **Crash checkpoints in production code.** `PaymentService` calls a `PaymentCheckpoints` hook at five points in a payment. In production it does nothing; the crash tests plug in an implementation that blocks there, so the process can be killed at an exact point ([TESTING.md](TESTING.md#crash-tests)).
- **JDBC, not an ORM.** Every statement is written out, so its locks and its isolation are visible in the code.
