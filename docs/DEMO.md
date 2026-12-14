# Running LedgerGuard: the demo, by hand, and the benchmark

How to run LedgerGuard and what to expect: the one-command demo, a recorded run, running the parts by hand, the settings, the dashboard and the benchmark. The endpoints are in [API.md](API.md).

## Contents

- [Prerequisites](#prerequisites)
- [The demo](#the-demo)
- [The traffic generator](#the-traffic-generator)
- [The simulated analysts](#the-simulated-analysts)
- [A run on 2026-12-13](#a-run-on-2026-12-13)
- [The dashboard](#the-dashboard)
- [Running it by hand](#running-it-by-hand)
- [Settings](#settings)
- [Benchmark](#benchmark)

## Prerequisites

- JDK 25, for example [Eclipse Temurin 25](https://adoptium.net/), with `JAVA_HOME` pointing at it
- [Docker Desktop](https://www.docker.com/products/docker-desktop/) (on Windows, with WSL 2), running
- [Python 3.14](https://www.python.org/downloads/), for the risk service. The demo creates `risk-service\.venv` from it the first time
- Git

Maven is not needed: `mvnw` downloads Maven 3.10.2 the first time it runs.

## The demo

On Windows, from the repository root:

```powershell
.\demo.cmd
```

It checks Docker, Java and Python, creates `risk-service\.venv` on the first run, starts PostgreSQL (`docker compose`), the risk service and the app, and opens **http://localhost:8081/dashboard**. Then it starts a traffic generator sending 20 payments a second, five simulated analysts (Asha, Ravi, Neha, Arjun and Priya) and their supervisor, Meera, who work the review desk.

| Command | What it does |
|---|---|
| `.\demo.cmd risk-stop` | Kills the risk service. Within a few payments the breaker opens and the fallback rules decide everything; nothing fails. |
| `.\demo.cmd risk-start` | Starts it again. The breaker's next trial call succeeds and the model decides again. |
| `.\demo.cmd analysts-stop` | Stops the simulated analysts and puts them off duty: their cases go to the shared queue, and new ones wait there. Put an analyst back on duty on the dashboard and act as them. |
| `.\demo.cmd analysts-start` | Starts the simulated analysts again: they go on duty and take queued cases. |
| `.\demo.cmd status` | What is running, who is deciding, the review desk, whether reconciliation is clean, the latest traffic and analyst numbers |
| `.\demo.cmd stop` | Stops everything and prints the traffic mix and what the simulated analysts did. The database container keeps its data. |

**Ports.** The app runs on **8081** (8080 is often taken); choose another with `-Port`, for example `.\demo.cmd start -Port 8082`. The risk service runs on **8090**; if another program holds 8090, the demo uses the next free port from 8091 to 8099 and says which (on the development laptop another program holds 8090, so the risk service runs on 8091).

**Other options:** `-Rate 50` (payments a second), `-Analysts Asha,Ravi,Neha,Arjun,Priya`, `-NoTraffic`, `-NoAnalysts` (no simulated analysts: work the cases yourself on the dashboard), `-NoBrowser`. Logs and process IDs are in `target\demo\`.

**The desk runs faster in the demo** than by default, so that things happen while you watch: a lease of 60 s instead of 15 min, a deadline 10 min after the payment instead of 2 h, and 1-minute deadline slots instead of 5.

**The demo database keeps its data** between runs. Old payments in review come first when the desk starts, because they are overdue. `docker compose down -v` deletes the demo database, with everything in it, for a fresh start.

The one-command demo is Windows-only (PowerShell 5.1). On macOS or Linux, [run the parts by hand](#running-it-by-hand); `demo/traffic.py` and `demo/analysts.py` run anywhere with Python 3.

## The traffic generator

`demo/traffic.py` (standard library only) sends a mix of payments between accounts it creates and funds. `python demo/traffic.py --help` lists its options; its default target is `http://127.0.0.1:8081`.

| Kind | Target share | What it sends | What should happen |
|---|---:|---|---|
| everyday | 85% | ₹100 to ₹5,000 between established accounts | POSTED |
| large | 6% | ₹1,00,000 to ₹2,50,000 | POSTED by the model; REVIEW by the fallback (`LARGE_AMOUNT`) |
| empties | 3% | a fresh account's whole balance to a never-paid account | DECLINED |
| most | 2% | 99.9% of a fresh account's balance to a never-paid account | REVIEW |
| overdraft | 2% | more than the balance | DECLINED, `INSUFFICIENT_FUNDS` |
| replay | 2% | a repeat of an earlier request with the same key | the original response, with `Idempotent-Replayed: true` |

## The simulated analysts

`demo/analysts.py` (standard library only) plays the five analysts on the [analyst desk](DESIGN.md#d14-push-assignment-with-rebalancing), and Meera, their supervisor. `python demo/analysts.py --help` lists the options; `--seed` (default 1) makes a run repeatable.

- Each analyst takes, among their own cases, the one whose lease ends first, and thinks about it for a random time (lognormal, median 6 s). They approve about 70% and decline the rest.
- They extend the lease when the thinking would run past it, and now and then anyway. They forget 5% of their cases until the lease runs out.
- About every 240 s each takes a break of 20 to 60 s, one analyst at a time; going on a break puts them off duty, so their cases move.
- Meera looks at the desk about every 15 s and moves at most one case each time (`MANUAL`): a case never extended whose lease ends within 15 s, before it times out; otherwise, when one analyst has at least two open cases more than another, one of the busier analyst's cases.

## A run on 2026-12-13

A 14-minute run of the v1.0.0 demo at 20 payments a second, on the demo database as it was (it already held earlier runs). After about 7.5 minutes the risk service was killed with `risk-stop`, and started again about 50 s later with `risk-start`.

**Traffic.** 17,115 requests in 856 s; **every one was answered 201**, and reconciliation was clean every time it was checked.

| Kind | Sent | Share | Outcomes |
|---|---:|---:|---|
| everyday | 14,532 | 84.9% | POSTED by the model 13,505; POSTED by the fallback 1,027 |
| large | 1,030 | 6.0% | POSTED by the model 943; REVIEW by the fallback, `LARGE_AMOUNT` 87 |
| empties | 513 | 3.0% | DECLINED by the model 480; by the fallback, `EMPTIES_ACCOUNT_TO_NEW_PAYEE` 33 |
| most | 351 | 2.1% | REVIEW by the model 323; by the fallback, `MOST_OF_BALANCE` 28 |
| overdraft | 343 | 2.0% | DECLINED, `INSUFFICIENT_FUNDS` 343 |
| replay | 346 | 2.0% | the stored response each time, with `Idempotent-Replayed: true` |

**Who decided.** Counted in the database: 15,255 payments by the model, 1,175 by the fallback rules, and 343 declined for insufficient funds before scoring. The 1,175 fallback decisions:

- **The outage** (`risk-stop` at 11:44:29 to the breaker closing at 11:45:20): 970 payments, 9 `UNAVAILABLE` (the 5 calls that opened the breaker and 4 trial calls, one every 10 s) and 961 `CIRCUIT_OPEN`.
- **A stall nobody caused** (198 payments). At 11:38:21, 8 risk calls timed out together (`TIMEOUT`), the breaker opened for 10 s and closed again on its first trial, and 190 payments were decided `CIRCUIT_OPEN` meanwhile. Its cause was not found; nothing in the demo stopped the service.
- **Single timeouts** (7 payments): calls that ran past 150 ms one at a time, without opening the breaker.

**The desk.** Counted in the database: 438 payments entered review, 323 held by the model and 115 by the fallback. When the demo stopped, 426 had been decided (291 approved, 135 declined) and 12 were still in review. From review to decision: p50 41.1 s, p90 110.7 s, max 181.0 s; p50 23.6 s for the model's cases and 64.1 s for the fallback's, most of which arrived during the outage.

There were 547 assignments: 481 as a case entered review or an analyst had room (`AUTO`), 51 after a lease ran out (`TIMEOUT`), 10 moved by Meera (`MANUAL`: 6 cases about to time out, 4 to even out the desk) and 5 handed over by an analyst going on a break (`OFF_DUTY`). 64 leases ran out and 33 were extended, none twice. The simulated analysts saw no errors. The API refused, as designed, 6 decisions by an analyst whose case had just moved (403 `NOT_ASSIGNEE`) and 4 extensions after the lease had run out (409 `LEASE_EXPIRED`).

During the outage, every payment of ₹1,00,000 or more went to review (the fallback's `LARGE_AMOUNT` rule), more than the five analysts cleared, and the shared queue grew. It held 18 cases three minutes after the restart, and was empty again when checked at 11:50:56, under six minutes after it.

![The dashboard during the outage: the breaker open, the fallback deciding, every analyst at their cap and 28 cases in the shared queue](images/fallback-circuit-open.png)

### An earlier run, without an outage

When the desk was built (M4b, 2026-12-10), a 5-minute run at 20 payments a second against a fresh database, with the risk service up throughout. The desk's code has not changed since.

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

## The dashboard

**http://localhost:8081/dashboard** with the demo (on the app's own port otherwise). One page with no build step, served by the app from `src/main/resources/static/dashboard/`. It follows the system's light or dark mode.

- Who is deciding: the model, the fallback rules, or the fallback with the breaker open; the model version and thresholds.
- Counts: payments, posted, in review, declined by risk and for funds, fallback decisions by reason, payments per second.
- The latest payments as they happen, with band, score, reasons and decider.
- The review desk: on duty, open cases against capacity, assigned, queued and the longest wait in the queue.
- One card per analyst: a duty toggle, open cases against their cap, cases cleared today, the age of their oldest open case, a countdown on each lease; and a form to add an analyst.
- "My cases": choose who you are acting as, and see their cases with lease countdowns and Approve, Decline and Extend buttons.
- The assignment log: every assignment, hand-over, timeout and decision, newest first.
- The review queue, most urgent first, with each case's analyst or queue position, deadline and wait, a form for a supervisor to reassign a case, and the check that `SUSPENSE` equals the total in review.
- p50 and p99 latency of the risk call and of the whole payment over the last two minutes, as a chart with a table view.
- The app's version, in the footer.

![The latency chart: risk call and whole payment, p50 and p99, per second](images/latency.png)

## Running it by hand

The commands are for Windows PowerShell. On macOS or Linux, use `./mvnw` instead of `.\mvnw`, `curl` instead of `curl.exe` and `.venv/bin/python` instead of `.\.venv\Scripts\python.exe`.

```powershell
git clone https://github.com/Manasva504/LedgerGuard.git
cd LedgerGuard
docker compose up -d --wait   # PostgreSQL on 127.0.0.1:5432, ready when this returns
.\mvnw spring-boot:run        # the app on http://localhost:8080
```

If port 8080 is taken, choose another for this terminal session first: `$env:SERVER_PORT = '8081'`.

Without the risk service, every payment is decided by the fallback rules. To score with the model, start it in another terminal ([setup](../risk-service/README.md#setup)). The app expects it on `http://127.0.0.1:8090`, or at the URL in `LEDGERGUARD_RISK_URL`:

```powershell
cd risk-service
.\.venv\Scripts\python.exe -m uvicorn risk_service.app:app --host 127.0.0.1 --port 8090 --timeout-keep-alive 30
```

The app has no analysts unless you name them: set `$env:LEDGERGUARD_ANALYSTS = 'Asha,Ravi'` before starting it, or add them with `POST /admin/analysts` or on the dashboard. Then check it:

```powershell
curl.exe http://localhost:8080/health
curl.exe http://localhost:8080/info
```

To stop, press `Ctrl+C` in the app's terminal, then run `docker compose down`. Add `-v` to also delete the database's data.

## Settings

All settings are in `src/main/resources/application.properties`, each with the reason for its value. Override any of them with `--name=value` on the command line or an environment variable.

| Setting | Default | What it does |
|---|---|---|
| `server.port` (`SERVER_PORT`) | `8080` | The app's port |
| `ledgerguard.risk.url` (`LEDGERGUARD_RISK_URL`) | `http://127.0.0.1:8090` | The risk service |
| `ledgerguard.risk.timeout` | `150ms` | One deadline for the whole risk call, connecting included |
| `ledgerguard.risk.breaker-failure-threshold` | `5` | Failed calls in a row that open the breaker |
| `ledgerguard.risk.breaker-open-duration` | `10s` | How long the breaker stays open before a trial call |
| `ledgerguard.risk.max-scoring-attempts` | `3` | Score-then-lock attempts before the fallback decides under the lock (`CONTENDED`) |
| `ledgerguard.risk.time-zone` | `Asia/Kolkata` | The zone of the model's hour-of-day feature |
| `ledgerguard.analysts` | empty | Analysts created at startup if missing |
| `ledgerguard.review.lease` | `15m` | How long an analyst holds a case before it is taken back |
| `ledgerguard.review.default-max-open-cases` | `5` | The cap of an analyst added without one |
| `ledgerguard.review.job-interval` | `1s` | How often the desk job expires leases and assigns queued cases; `0` turns it off |
| `ledgerguard.review.sla` | `2h` | Deadline: time in `REVIEW` plus this |
| `ledgerguard.review.deadline-slot` | `5m` | Deadlines in the same slot count as equally urgent |
| `ledgerguard.review.time-zone` | `Asia/Kolkata` | Where "cleared today" starts at midnight |

The database timeouts are explained in [DESIGN.md](DESIGN.md#smaller-decisions).

## Benchmark

`bench\run.ps1` measures `POST /payments` over real HTTP against the demo's app, twice: with the risk service up, then killed. It stops the demo's traffic generator first, and restarts the risk service at the end. `bench/Benchmark.java` is a single-file Java program (`java bench/Benchmark.java --help` lists its options): 16 clients on virtual threads, each sending its next payment as soon as the last one is answered, ₹100 to ₹5,000 from its own sender (funded with ₹10 lakh) to one of 50 receivers. It warms up for 5 s, measures for 30 s, then checks reconciliation. Senders get ₹10 lakh, not more: from balances of ₹1 crore and up the model sends a sizeable share of everyday payments to review (22% in a first M4 run at ₹10 crore), and the benchmark measures the normal path.

```powershell
.\demo.cmd start -NoTraffic -NoAnalysts
powershell -NoProfile -ExecutionPolicy Bypass -File bench\run.ps1
```

Results on one Windows 11 laptop (16 logical CPUs, Java 25), with PostgreSQL in Docker Desktop and everything on the same machine, on 2026-12-13 with v1.0.0 ([`bench/results.json`](../bench/results.json)):

| Scenario | Payments/s | p50 ms | p95 ms | p99 ms | max ms | Decided by | Non-201 | Reconciliation |
|---|---:|---:|---:|---:|---:|---|---:|---|
| Scoring on | 182.8 | 78.55 | 150.93 | 197.67 | 277.15 | the model: 5,484 of 5,484 | 0 | clean |
| Risk service down | 462.7 | 32.36 | 55.64 | 71.41 | 140.65 | the fallback: 13,877 with the breaker open, 3 calls `UNAVAILABLE` | 0 | clean |

A run a minute earlier gave 182.1 and 466.2 payments/s, with the same outcomes: no non-201, reconciliation clean.

What the numbers say:
- **The risk service is the limit with scoring on.** It runs as one uvicorn process, and parsing, features and reason codes hold Python's GIL (the [model card](../risk-service/MODEL_CARD.md#latency) shows the same limit). The 150 ms deadline was never reached: every scored payment was decided by the model.
- **With the risk service down, payments get faster**, because the breaker skips the call. That is the point of the breaker, not a recommendation: those payments were decided by the fallback rules.
- **Compared with M4.** The same benchmark on 2026-12-08, before the analyst desk (M4b) changed the payment path, gave 189.0 payments/s (p99 221.39 ms) with scoring on and 526.2 (p99 64.42 ms) with the risk service down. Both v1.0.0 runs were lower, the fallback case by about 12%. M4b routes a REVIEW payment to the desk after its commit (the benchmark's payments are all allowed, so none is routed), and the demo database has grown since; which of these, if either, explains the difference was not measured.

These are numbers from one laptop, not a capacity claim; rerun the script on your machine.
