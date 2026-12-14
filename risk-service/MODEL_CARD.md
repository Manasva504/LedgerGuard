# Model card: LedgerGuard fraud model `xgb-07f0c1d8942f`

Scores a LedgerGuard payment, from one customer account to another, for fraud before any money moves. Served by the risk service in this folder (`POST /score`). Trained and measured on PaySim, a public **simulated** dataset.

> [!WARNING]
> **This model would wrongly decline honest customers who send their whole balance.** In real life, honest customers sometimes send their entire balance to a new account, for example when moving savings to another bank or closing an account. PaySim never shows this: its genuine customers never send exactly their balance, and its fraudsters almost always do. The model learned that rule. It declines a payment of the whole balance at any amount, at any hour, even to an established account (golden example below: score 0.9951, DECLINE), and it sends 99.9% of the balance to an empty account to review. **A real deployment needs real payment data and retraining.** This model demonstrates the method; it is not fit for real payments.

## Summary

| | |
|---|---|
| Model | XGBoost, 349 trees of depth 4, on 6 features. Model version = `xgb-` + the first 12 hex digits of the model file's SHA-256 |
| Output | A score from 0 to 1, a band (ALLOW, REVIEW or DECLINE), up to 3 reason codes |
| Thresholds (D8) | DECLINE at score ≥ 0.9940; REVIEW from 0.0010 up to 0.9940; ALLOW below 0.0010. Chosen on the validation days |
| Training data | PaySim TRANSFER rows that LedgerGuard would score: 25,397 payments, 4,092 of them fraud |
| Test (days 14–17) | 4,911 payments, 534 fraud. PR-AUC 1.0000. DECLINE caught 534 of 534 frauds and no genuine payment. 34 payments (0.69%, 8.5 a day) went to review, none of them fraud |
| Late test (days 18–31) | 3,244 payments, 1,812 fraud. DECLINE caught 1,809; the other 3 went to review; no fraud was allowed through |
| Latency | p50 2.4 ms, p99 5.9 ms over HTTP; about 1 ms of that is the model |
| Intended use | The LedgerGuard demo: M4 calls it from the payments API |

**Read the perfect numbers as a fact about PaySim, not about this model.** A one-line rule, "decline when the amount equals the source balance", catches 96.6% of the test fraud at 100% precision. PaySim's fraud is almost separable by construction. The [limitations](#limitations) say what that means for real use.

Every number here comes from [reports/results.md](reports/results.md) and [reports/metrics.json](reports/metrics.json), which training generates, and from [reports/latency.json](reports/latency.json). The data analysis is in [reports/data_analysis.md](reports/data_analysis.md).

## Intended use

- **Use:** scoring LedgerGuard payments in this project's demo. M4 wires it into `POST /payments`: DECLINE declines the payment, REVIEW holds it for a person, ALLOW lets it through. All three happen before money moves (D6).
- **Users:** LedgerGuard's payments API, which calls the service from the same machine. The service has no authentication and listens on 127.0.0.1 only.
- **Not for:** real payments or real customers; any decision about a person; any data other than LedgerGuard payments.

## Data

[PaySim](https://www.kaggle.com/datasets/ealaxi/paysim1) is a simulated mobile-money service. According to its description, it was calibrated on one month of real transaction logs from a mobile-money service in an African country. It has 6,362,620 transactions over 743 hourly steps (31 days); 8,213 of them (0.129%) are fraud. The CSV is not in this repository: training reads its path from `PAYSIM_CSV` and records the file's SHA-256 (`16910f90577b0d98…`).

**Currency.** PaySim's amounts are in an unnamed local currency. Here 1 PaySim unit is treated as 1 rupee: 100 paise.

### Which rows are LedgerGuard payments

| Type | Transactions | Fraud | Fraud rate |
|---|---|---|---|
| CASH_OUT | 2,237,500 | 4,116 | 0.184% |
| PAYMENT | 2,151,495 | 0 | 0.000% |
| CASH_IN | 1,399,284 | 0 | 0.000% |
| TRANSFER | 532,909 | 4,097 | 0.769% |
| DEBIT | 41,432 | 0 | 0.000% |

A LedgerGuard payment moves money between two customer accounts inside the ledger. Only TRANSFER matches that:
- CASH_OUT is a cash withdrawal through an agent.
- PAYMENT goes to merchants, who have no balances in PaySim.
- CASH_IN and DEBIT move money into or out of the service.

**The model is trained and tested on TRANSFER only.** That leaves out half of PaySim's fraud, the CASH_OUT half. PaySim's fraudster transfers the money to a mule account and then cashes it out. LedgerGuard would see the transfer, never the cash-out.

**Only payments within the balance are scored.** LedgerGuard declines insufficient funds before it scores a payment (D6), so the model only ever sees 0 < amount ≤ source balance. That keeps 25,397 of 532,909 transfers:
- 4,092 of the 4,097 frauds;
- but only 21,305 of 528,812 genuine transfers.

That's because PaySim's genuine balances are inconsistent: 96% of genuine transfers exceed their recorded source balance, and 53% start from a balance of 0. The scored population is therefore 16.1% fraud, far more than any real payment stream.

![Payments LedgerGuard would score, per day](reports/daily_volume.png)

## Features

LedgerGuard sends five raw facts about a payment. The service computes the sixth feature, the ratio, and refuses payments outside the ranges below. Training and serving call the same function (`risk_service/features.py`), so the two cannot compute a feature differently.

| Feature | Meaning | How LedgerGuard computes it at payment time (M4) | From PaySim |
|---|---|---|---|
| `amount_paise` | The payment's amount, 1 to 10¹² | `amountPaise` of the payment request | `amount` × 100 |
| `from_balance_paise` | Source balance before the payment | Read from the source account's row before the payment's transaction, without a lock, so the HTTP call holds no lock. Inside the transaction the account is locked and its balance must still equal what was scored, or the payment is scored again (see below) | `oldbalanceOrg` × 100 |
| `to_balance_paise` | Destination balance before the payment | The same read, for the destination account | `oldbalanceDest` × 100 |
| `amount_to_from_balance` | Amount ÷ source balance; 1.0 means the payment empties the account | Computed by the risk service | derived |
| `hour_of_day` | Local hour of the payment, 0–23 | The database clock's hour in Asia/Kolkata (`EXTRACT(HOUR FROM now() AT TIME ZONE 'Asia/Kolkata')`), in the same read; checked again under the lock, so it is the hour of the payment's creation | `step` mod 24 |
| `to_prior_incoming_count` | How many payments the destination received before | `SELECT count(*) FROM payments WHERE to_account_id = ? AND status = 'POSTED'`, in the same read, using the partial index `payments_posted_to_account_idx` | TRANSFERs into `nameDest` in strictly earlier steps |

**Read before the lock (M4).** LedgerGuard reads these facts in one statement, calls the service with no transaction open, then locks both accounts. If the source balance or the hour changed in between, it scores again; after 3 attempts the fallback rules decide under the lock (fallback reason `CONTENDED`). So the source balance and the hour the model saw are always the ones the payment is made with. The destination balance and the count are not re-checked: a payment into the destination in between can make them slightly stale, which only matters for a destination being paid at that very moment.

In PaySim, rows within one step (one hour) are not in time order. So a transfer in the same step never counts towards `to_prior_incoming_count`: the count can only undercount, never use the future. It counts every earlier TRANSFER, of any amount and either label, including the ones the funds filter removes, because those transfers still happened in the simulation.

### Columns not used, and why

| Column | Why it is excluded |
|---|---|
| `newbalanceOrig`, `newbalanceDest` | Balances after the transaction: known only after money moves, but the decision comes before (D6). They also give the label away: `newbalanceDest ≠ oldbalanceDest + amount` for 99.95% of fraud against 22% of genuine transfers |
| `isFlaggedFraud` | PaySim's own rule engine, not something LedgerGuard has. Set on 16 rows, all fraud: it leaks the label |
| `isFraud` | The label |
| `nameOrig`, `nameDest` | Account identifiers. As features they would only memorise accounts. `nameDest` is used only to count earlier incoming transfers |
| `step` | Absolute time would not carry over to new data. Used only for the time split and for `hour_of_day` |
| `type` | Always TRANSFER after filtering |

The guard is enforced in code, and `tests/test_leakage.py` checks each part:
- Training never loads `newbalanceOrig`, `newbalanceDest` or `isFlaggedFraud`.
- A name check refuses any feature, raw input or model bundle whose column name contains `newbalance`, `isflaggedfraud` or `isfraud`, ignoring case and punctuation.
- The API refuses unknown fields.

One test trains on a copy of the data whose post-transaction columns give the label away completely. It gets a byte-identical model.

## Split by time

PaySim's step is an hour. Earlier hours train the model, later hours test it; nothing is shuffled.

| Part | Steps | Days | Payments | Fraud | Fraud rate | Used for |
|---|---|---|---|---|---|---|
| Train | 1–240 | 1–10 | 12,811 | 1,345 | 10.5% | fitting |
| Validation | 241–312 | 11–13 | 4,431 | 401 | 9.0% | the number of trees, the thresholds |
| Test | 313–408 | 14–17 | 4,911 | 534 | 10.9% | the main results |
| Late test | 409–743 | 18–31 | 3,244 | 1,812 | 55.9% | a second, separate test |

From step 409 (day 18), PaySim's genuine traffic collapses while its fraud continues at the same pace, so a day's fraud share jumps from about 10% to 36–100% (chart above). Mixing those days into the test would change its class balance completely. They are reported separately instead, as a check of the same thresholds under a very different mix.

## Training

Three models, on the same split and the same six features:

1. **Rule baseline:** flag when the amount equals the source balance. No training.
2. **Logistic regression** (scikit-learn), on an encoding of the same facts:
   - logs of amounts, balances and the count;
   - flags for "empties the account", "empty destination" and "never paid";
   - one-hot hour;
   - standardised, `class_weight="balanced"`.
3. **XGBoost** (the served model):
   - `hist` trees of depth 4, learning rate 0.05, row and column subsampling 0.8;
   - `scale_pos_weight` 8.52, the genuine-to-fraud ratio in train, to handle the class imbalance;
   - early stopping on validation log loss with patience 100, up to 2,000 rounds. It stopped at 349 trees.

Seed 42 everywhere, and 4 training threads. A rerun gives a byte-identical model file, metrics and charts; the tests check this.

**Two changes from the original plan**, both made after the first training run:

1. **Early stopping watches log loss, not PR-AUC.** Validation PR-AUC reached 1.0 after 2 trees. Early stopping on it kept a 2-tree model whose scores all sat between 0.45 and 0.55 (20 distinct values), so the thresholds had almost nothing to choose between. Validation log loss kept improving until tree 349.
2. **A refined DECLINE rule.** The plan said "the lowest threshold with validation precision ≥ 99%". Below the last fraud, that lowest threshold keeps adding genuine payments for as long as precision stays above 99%, and catches no more fraud. In the first run it declined 3 more genuine payments than necessary. The rule is now: of the thresholds that reach the precision, those that catch the most fraud; of those, the highest.

## Results

All on the test days (14–17) unless the column says otherwise. PR-AUC is average precision; random scores would get the fraud rate. Accuracy is never reported: on fraud data a model that flags nothing scores high accuracy.

| Model | Validation PR-AUC | Test PR-AUC | Test ROC-AUC | Late test PR-AUC |
|---|---|---|---|---|
| Random scores (= fraud rate) | 0.0905 | 0.1087 | 0.5000 | 0.5586 |
| Rule: amount = source balance | 0.9592 | 0.9700 | 0.9831 | 0.9786 |
| Logistic regression | 1.0000 | 1.0000 | 1.0000 | 1.0000 |
| XGBoost (served) | 1.0000 | 1.0000 | 1.0000 | 1.0000 |

What the chosen thresholds do (95% Wilson intervals in [results.md](reports/results.md)):

| | Validation | Test | Late test |
|---|---|---|---|
| Payments | 4,431 | 4,911 | 3,244 |
| Declined (all fraud) | 401 | 534 | 1,809 |
| Decline precision | 100.0% | 100.0% | 100.0% |
| Decline recall | 100.0% (401/401) | 100.0% (534/534) | 99.8% (1,809/1,812) |
| Genuine payments declined | 0 | 0 | 0 |
| Sent to review | 44 (0.99%, 14.7 a day) | 34 (0.69%, 8.5 a day) | 28 (0.86%, 2.0 a day) |
| Fraud in the review queue | 0 | 0 | 3 (10.7%) |
| Recall, review or decline | 100.0% | 100.0% | 100.0% |
| Fraud allowed through | 0 | 0 | 0 |

![Precision-recall curves on the test days](reports/pr_curve.png)

![Decision matrix on the test days](reports/confusion_matrix.png)

**Baselines at their own thresholds (test days).** The rule flags 516 payments, all fraud: recall 96.6%. Logistic regression, with thresholds chosen by the same rules (DECLINE ≥ 0.6458, REVIEW ≥ 0.0245), declines the same 534 frauds and sends 49 genuine payments (1.0%) to review. On PaySim, XGBoost's only advantage over logistic regression is a smaller review queue. The ablations below show why: one feature does nearly all the work.

**Precision at a realistic fraud rate.** On the test days 10.9% of payments are fraud; real payment fraud is far rarer. None of the 4,377 genuine test payments was declined. With that sample, the false-decline rate is at most 0.068%: a one-sided 95% upper bound, the "rule of three". With the same recall at that worst-case rate, decline precision would be 93.7% at a 1% fraud rate and 59.4% at 0.1%. The measured rate (0%) would keep it at 100%. The test set is too small to tell those apart.

## Thresholds and trade-offs (D8)

| Band | Score | How it was chosen, on the validation days |
|---|---|---|
| DECLINE | ≥ 0.9940 | Catches the most fraud with precision ≥ 99% over at least 20 declines; of those thresholds, the highest |
| REVIEW | 0.0010 to 0.9940 | The band holding the closest to 1% of payments |
| ALLOW | < 0.0010 | Everything else |

Both thresholds are stored in the model's metadata file (`models/fraud-model.meta.json`) and returned by `GET /health`. They belong to this model version only. The scores are not calibrated probabilities: class weighting pushes them towards fraud.

**For the served model there is nothing to trade.** Every DECLINE precision target from 95% to 100% gives the same threshold, 0.9940, with the same test result: 534 of 534 frauds, 0 genuine. The review band only changes the queue:

| Review share (validation) | REVIEW ≥ | Test queue | A day | Fraud in it | Recall, review or decline |
|---|---|---|---|---|---|
| 0.5% | 0.0013 | 20 (0.41%) | 5.0 | 0 | 100.0% |
| **1% (chosen)** | **0.0010** | **34 (0.69%)** | **8.5** | **0** | **100.0%** |
| 2% | 0.0007 | 84 (1.71%) | 21.0 | 0 | 100.0% |

**The trade-off appears once the strongest signal is gone.** This is the ablation without source-balance features: the model may not use the source balance or the amount-to-balance ratio. Test days:

| DECLINE precision target | DECLINE ≥ | Declined | Precision | Recall | Genuine declined |
|---|---|---|---|---|---|
| 95% | 0.9586 | 301 | 97.0% | 54.7% | 9 |
| 98% | 0.9735 | 285 | 97.2% | 51.9% | 8 |
| **99%** | **0.9946** | **222** | **99.5%** | **41.4%** | **1** |
| 99.5% | 0.9951 | 219 | 99.5% | 40.8% | 1 |

| Review share | REVIEW ≥ | Test queue | A day | Fraud in it | Recall, review or decline |
|---|---|---|---|---|---|
| 0.5% | 0.9874 | 31 (0.63%) | 7.8 | 30 | 47.0% |
| **1%** | **0.9732** | **63 (1.28%)** | **15.8** | **56** | **51.9%** |
| 2% | 0.9311 | 110 (2.24%) | 27.5 | 92 | 58.6% |

Here each point of DECLINE recall costs declined honest customers, and a bigger review queue buys recall at a predictable cost in staff time. That's the decision D8 makes on real data. On PaySim's full features it is moot.

## Ablations

Each variant drops one family of features and gets its own thresholds from validation. Test days.

| Variant | Trees | PR-AUC | ROC-AUC | Decline precision | Decline recall | Genuine declined | Review share | Recall, review or decline | Late test PR-AUC |
|---|---|---|---|---|---|---|---|---|---|
| All features (served model) | 349 | 1.0000 | 1.0000 | 100.0% | 100.0% | 0 | 0.69% | 100.0% | 1.0000 |
| Without source-balance features | 969 | 0.8427 | 0.9705 | 99.5% | 41.4% | 1 | 1.28% | 51.9% | 0.9712 |
| Without destination features | 302 | 1.0000 | 1.0000 | 100.0% | 99.6% | 0 | 1.22% | 100.0% | 1.0000 |
| Without hour of day | 277 | 1.0000 | 1.0000 | 100.0% | 99.8% | 0 | 0.61% | 100.0% | 1.0000 |

Without the source balance, PR-AUC falls from 1.00 to 0.84 and decline recall from 100% to 41%. Without the destination features or the hour, almost nothing changes. The model's skill is the "empties the account" signal.

## Seed stability

The served model's training repeated with five other seeds. Test days.

| Seed | Trees | PR-AUC | Decline precision | Decline recall | Genuine declined | Review share |
|---|---|---|---|---|---|---|
| 0 | 356 | 1.0000 | 100.0% | 99.8% | 0 | 0.88% |
| 1 | 348 | 1.0000 | 100.0% | 100.0% | 0 | 0.71% |
| 2 | 347 | 1.0000 | 100.0% | 99.8% | 0 | 0.67% |
| 3 | 321 | 1.0000 | 100.0% | 99.8% | 0 | 0.69% |
| 4 | 329 | 1.0000 | 100.0% | 99.6% | 0 | 0.77% |
| mean ± sd | 340 ± 15 | 1.0000 ± 0.0000 | 100.0% ± 0.0% | 99.8% ± 0.1% | | 0.75% ± 0.08% |

## Reason codes

Each reason code names a feature that pushed the score towards fraud. They come from TreeSHAP: XGBoost's exact per-feature contributions in log-odds, which add up to the score's log-odds. The response lists up to the 3 largest positive contributions of at least 0.01, largest first, each with the feature's value for that payment.

| Code | Feature |
|---|---|
| `AMOUNT` | `amount_paise` |
| `SOURCE_BALANCE` | `from_balance_paise` |
| `DESTINATION_BALANCE` | `to_balance_paise` |
| `AMOUNT_TO_SOURCE_BALANCE` | `amount_to_from_balance` |
| `HOUR_OF_DAY` | `hour_of_day` |
| `DESTINATION_PRIOR_PAYMENTS` | `to_prior_incoming_count` |

The codes are neutral on purpose. A feature can raise the risk at either end of its range: a destination balance of 0 is suspicious, and so is a very large one. The value returned with the code shows which end it was.

## What the model learned

The golden examples below are scored when the model is trained, stored in its metadata, and checked by CI against the committed model, to 10⁻⁶.

| Payment | Score | Band | Reason codes |
|---|---|---|---|
| empties the account into an empty, never-paid account at 03:00 | 0.999967 | DECLINE | AMOUNT_TO_SOURCE_BALANCE, DESTINATION_BALANCE, HOUR_OF_DAY |
| small payment to an established account at 14:00 | 0.000011 | ALLOW | – |
| half the balance to an empty, never-paid account at 22:00 | 0.000240 | ALLOW | DESTINATION_BALANCE, DESTINATION_PRIOR_PAYMENTS |
| the whole balance to an established account at 14:00, like moving savings | 0.995106 | DECLINE | AMOUNT_TO_SOURCE_BALANCE |
| 99.9% of the balance to an empty, never-paid account at 14:00 | 0.001136 | REVIEW | DESTINATION_BALANCE, DESTINATION_PRIOR_PAYMENTS |
| ₹50 lakh of a ₹5 crore balance to an empty, never-paid account at 14:00 | 0.994239 | DECLINE | AMOUNT, SOURCE_BALANCE, DESTINATION_BALANCE |

In effect the model is two rules, and both come from how PaySim simulates fraud:

1. **Sending exactly the whole balance is declined.** 3,943 of the 4,092 scored frauds empty the account; no genuine scored payment does. The step is sharp: 99.9% of the balance is at most reviewed.
2. **Large amounts to an empty, never-paid account are declined.** PaySim's fraudster moves at most 10,000,000 in one transaction, so it empties a larger balance in chunks of exactly that amount. Genuine transfers have no such limit. 145 of the 149 scored frauds that don't empty the account are such chunks; no genuine scored payment has that amount. The model turned this into a broader rule: any payment of ₹35,23,090 or more to an empty account that has never been paid is declined, whatever the source balance. Large payments to an established account go to review instead.

Only 4 of the 4,092 scored frauds fit neither rule.

## Latency

Measured by `scripts/measure_latency.py`:
- the real service: uvicorn with one worker on 127.0.0.1;
- a keep-alive Python client on the same machine (Windows 11, Intel 16 logical CPUs, Python 3.14.6);
- 200 warm-up requests, then 5,000 timed requests with varied payments.

Every response was checked to be a 200.

| | p50 | p95 | p99 | max |
|---|---|---|---|---|
| HTTP, one request at a time | 2.39 ms | 3.83 ms | 5.89 ms | 18.20 ms |
| HTTP, 8 clients at once (578 requests/s) | 13.42 ms | 18.90 ms | 23.93 ms | 66.42 ms |
| The model alone, in process (features, prediction, reason codes) | 1.04 ms | 1.91 ms | 3.57 ms | 8.72 ms |

Scoring runs on a worker thread, so slow requests don't block the server. The concurrent run shows the limit of one worker: parsing, features and reason codes hold Python's GIL, so 8 clients queue for it. More uvicorn workers (processes) would scale throughput. Latency on other machines will differ; rerun the script there.

## Limitations

1. **Honest customers who send their whole balance would be declined.** People do this when they move their savings to another bank, close an account or pay for something large with everything they have. PaySim has no such genuine payments, so the model declines every payment of exactly the whole balance, whatever its size, hour or destination. Paying 99.9% of the balance to a new account goes to review. **A real deployment would need real payment data and retraining before it could decide anyone's payment.**
2. **Large legitimate payments would be declined or reviewed.** A property deposit or a business payment of ₹35,23,090 or more to an empty account that has never been paid is declined; to an established account, it goes to review. That's PaySim's limit on its fraudster at work, not evidence of fraud.
3. **The data is simulated and nearly separable.** Perfect test metrics are a property of PaySim. They say nothing about real fraud, which adapts to the rules that stop it. A fraudster who leaves ₹1 in the account is no longer declined: the payment goes to review if the destination is empty and has never been paid, and is allowed otherwise.
4. **The fraud rate is unrealistic.** The scored payments are 10.9% fraud on the test days, because of the funds filter and PaySim's inconsistent genuine balances. At realistic rates, precision can only be bounded: down to 93.7% at a 1% fraud rate and 59.4% at 0.1% in the worst case (above).
5. **The test set is small.** 534 test frauds and 4,377 genuine payments; [results.md](reports/results.md) gives every proportion with its 95% interval.
6. **Half of PaySim's fraud is out of scope.** Only TRANSFERs are scored, and only those within the balance.
7. **No sender history.** Recent payments, time since the last one, account age: LedgerGuard could compute them, but PaySim cannot teach them. Only 783 of 532,839 TRANSFER senders (0.15%) had sent or received anything before.
8. **Cold start.** In a new LedgerGuard database every account has `to_prior_incoming_count` = 0, so every destination looks never paid until history builds up. M4 does not correct for it. A count of 0 pushes scores up: for payments of ₹100 to ₹5,000 from a ₹1 crore balance to an account holding ₹1,000, the committed model reviews 36 of 96 amount and hour combinations with a count of 0, and none with a count of 10. The demo's traffic generator pays a fixed set of receivers, so their history builds as it runs.
9. **Assumptions about units and time.** 1 PaySim unit is taken as ₹1, and `step` mod 24 as the local hour. Neither is documented by PaySim. The hour feature barely matters (ablation above).
10. **Decisions can depend on the hour of day.** The hour is the database clock's hour in Asia/Kolkata, so near a threshold the same payment gets a different band at a different time: a ₹100 payment from a ₹1 crore balance to an account holding ₹1,000 that has never been paid goes to review from 00:00 to 08:59 and is allowed from 09:00. This was found when a test of the live service failed only when run after midnight ([TESTING.md](../docs/TESTING.md#the-real-model-after-midnight)); tests that use the real model now check their facts at all 24 hours.
11. **Scores are not probabilities.** Class weighting inflates them. Use the bands, and only with this model version's thresholds.
12. **No monitoring or retraining.** Nothing detects drift. A new model needs new thresholds from its own validation data.
13. **Fairness cannot be assessed.** The model uses no personal attributes. Behaviour features can still weigh on some groups more than others (for example, people closing accounts), and simulated data cannot show it.

## Reproduce

```powershell
cd risk-service
py -3.14 -m venv .venv
.\.venv\Scripts\python.exe -m pip install -r requirements-dev.txt
$env:PAYSIM_CSV = 'C:\path\to\PS_20174392719_1491204439457_log.csv'
.\.venv\Scripts\python.exe -m risk_service.analysis   # reports/data_analysis.md, daily_volume.png (about 30 s)
.\.venv\Scripts\python.exe -m risk_service.train      # models/, reports/ (about 15 s)
.\.venv\Scripts\python.exe -m pytest -m dataset       # retrains both and compares with the committed files, byte for byte
```

The model file's SHA-256 starts with `07f0c1d8942f`, which is the model version. Library versions are in `requirements.txt` and in the model's metadata. Results were produced with Python 3.14.6, numpy 2.5.5, pandas 3.1.2, scikit-learn 1.9.1, scipy 1.18.1 and xgboost-cpu 3.4.1.
