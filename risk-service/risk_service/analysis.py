"""Data analysis of PaySim: class balance, fraud by type, and the quirks that shape the model.

    python -m risk_service.analysis [--data PATH] [--reports-dir DIR]

Writes reports/data_analysis.md and reports/daily_volume.png. Unlike training, this module reads every
column, including the leaking ones, precisely to show why they are excluded.
"""

from __future__ import annotations

import argparse
import sys
import time
from pathlib import Path

import numpy as np
import pandas as pd

from risk_service import config, paysim
from risk_service.split import PARTS, TimeSplit

_ALL_DTYPES = {"step": "int32", "type": "str", "amount": "float64", "nameOrig": "str",
               "oldbalanceOrg": "float64", "newbalanceOrig": "float64", "nameDest": "str",
               "oldbalanceDest": "float64", "newbalanceDest": "float64", "isFraud": "int8",
               "isFlaggedFraud": "int8"}
_CHUNK = 1_000_000


def pct(part, whole, digits: int = 2) -> str:
    return f"{100 * float(part) / float(whole):.{digits}f}%" if whole else "–"  # floats: counts may be int8


def table(header: list[str], rows: list[list]) -> str:
    lines = ["| " + " | ".join(header) + " |", "|" + "|".join("---" for _ in header) + "|"]
    lines += ["| " + " | ".join(str(cell) for cell in row) + " |" for row in rows]
    return "\n".join(lines)


def run(path: Path, reports_dir: Path, split: TimeSplit = TimeSplit(), make_plots: bool = True,
        log=print) -> str:
    clock = time.perf_counter()
    by_type, per_day, per_step, flagged, transfers = [], [], [], [], []
    cash_out = {"rows": [0, 0], "scored": [0, 0], "drain": [0, 0]}
    rows = 0
    for chunk in pd.read_csv(path, dtype=_ALL_DTYPES, chunksize=_CHUNK):
        rows += len(chunk)
        by_type.append(chunk.groupby("type")["isFraud"].agg(["size", "sum"]))
        per_day.append(chunk.groupby((chunk["step"] - 1) // 24 + 1)["isFraud"].agg(["size", "sum"]))
        per_step.append(chunk.groupby("step")["isFraud"].agg(["size", "sum"]))
        flagged.append(chunk[chunk["isFlaggedFraud"] == 1].groupby(["type", "isFraud"]).size())
        transfers.append(chunk[chunk["type"] == paysim.PAYMENT_TYPE])
        co = chunk[chunk["type"] == "CASH_OUT"]
        for label in (0, 1):
            part = co[co["isFraud"] == label]
            cash_out["rows"][label] += len(part)
            cash_out["scored"][label] += int(((part["amount"] > 0) & (part["amount"] <= part["oldbalanceOrg"])).sum())
            cash_out["drain"][label] += int(((part["amount"] > 0) & (part["amount"] == part["oldbalanceOrg"])).sum())
    log(f"pass 1: {rows:,} rows  [{time.perf_counter() - clock:.1f}s]")

    by_type = pd.concat(by_type).groupby(level=0).sum().sort_values("size", ascending=False)
    per_day = pd.concat(per_day).groupby(level=0).sum()
    per_step = pd.concat(per_step).groupby(level=0).sum()
    flagged = pd.concat(flagged).groupby(level=[0, 1]).sum() if flagged else pd.Series(dtype=int)
    transfers = pd.concat(transfers, ignore_index=True)
    total_fraud = int(by_type["sum"].sum())

    # Pass 2: do TRANSFER senders have any transaction in an earlier step, as sender or receiver?
    first_step = transfers.groupby("nameOrig")["step"].min()
    earlier_as_origin, earlier_as_dest = set(), set()
    for chunk in pd.read_csv(path, usecols=["step", "nameOrig", "nameDest"],
                             dtype={"step": "int32", "nameOrig": "str", "nameDest": "str"}, chunksize=_CHUNK):
        earlier_as_origin.update(chunk.loc[chunk["step"] < chunk["nameOrig"].map(first_step), "nameOrig"])
        earlier_as_dest.update(chunk.loc[chunk["step"] < chunk["nameDest"].map(first_step), "nameDest"])
    with_history = len(earlier_as_origin | earlier_as_dest)
    log(f"pass 2: sender history  [{time.perf_counter() - clock:.1f}s]")

    genuine_t = transfers[transfers["isFraud"] == 0]
    fraud_t = transfers[transfers["isFraud"] == 1]

    def quirk(name, condition):
        g = int(condition(genuine_t).sum())
        f = int(condition(fraud_t).sum())
        return [name, f"{g:,} ({pct(g, len(genuine_t))})", f"{f:,} ({pct(f, len(fraud_t))})"]

    payments = paysim.scored_payments(transfers)
    genuine_s = payments[payments["is_fraud"] == 0]
    fraud_s = payments[payments["is_fraud"] == 1]

    def scored(name, condition):
        g = int(condition(genuine_s).sum())
        f = int(condition(fraud_s).sum())
        return [name, f"{g:,} ({pct(g, len(genuine_s))})", f"{f:,} ({pct(f, len(fraud_s))})"]

    prior = payments["to_prior_incoming_count"]
    buckets = pd.cut(prior, [-1, 0, 1, 4, np.inf], labels=["0", "1", "2–4", "5 or more"])
    by_prior = payments.groupby(buckets, observed=False)["is_fraud"].agg(["size", "sum"])
    days = (payments["step"] - 1) // 24 + 1
    scored_day = payments.groupby(days)["is_fraud"].agg(["size", "sum"]).reindex(per_day.index, fill_value=0)
    by_hour = payments.groupby("hour_of_day")["is_fraud"].agg(["size", "sum"])
    ranges = split.ranges(int(per_step.index.max()))

    md = [
        "# PaySim data analysis",
        "",
        "Generated by `python -m risk_service.analysis`; do not edit by hand. Dataset: "
        f"`{path.name}` ({rows:,} rows). Steps are hours: step 1–24 is day 1.",
        "",
        "## Class balance",
        "",
        f"{total_fraud:,} of {rows:,} transactions are fraud ({pct(total_fraud, rows, 3)}), about 1 in "
        f"{round(rows / total_fraud):,}.",
        "",
        "## Fraud by transaction type",
        "",
        table(["Type", "Transactions", "Fraud", "Fraud rate"],
              [[t, f"{int(r['size']):,}", f"{int(r['sum']):,}", pct(r["sum"], r["size"], 3)]
               for t, r in by_type.iterrows()]),
        "",
        "Fraud happens only in TRANSFER and CASH_OUT. LedgerGuard's payments are transfers between two "
        "customer accounts inside the ledger, which matches TRANSFER only: CASH_OUT is a cash withdrawal "
        "through an agent, PAYMENT goes to merchants (who have no balances in PaySim), CASH_IN and DEBIT "
        "move money in and out of the service. The model is trained and tested on TRANSFER.",
        "",
        "## isFlaggedFraud",
        "",
        table(["Type", "isFraud", "Rows with isFlaggedFraud = 1"],
              [[t, label, f"{int(n):,}"] for (t, label), n in flagged.items()]),
        "",
        "PaySim's own rule engine flagged only these rows, all of them fraud: the column leaks the label.",
        "",
        "## TRANSFER quirks",
        "",
        table(["TRANSFER rows where …", "Genuine", "Fraud"], [
            quirk("all", lambda d: pd.Series(True, index=d.index)),
            quirk("amount > source balance before (oldbalanceOrg)", lambda d: d["amount"] > d["oldbalanceOrg"]),
            quirk("source balance before is 0", lambda d: d["oldbalanceOrg"] == 0),
            quirk("newbalanceOrig ≠ oldbalanceOrg − amount", lambda d: (d["oldbalanceOrg"] - d["amount"] - d["newbalanceOrig"]).abs() > 0.01),
            quirk("newbalanceDest ≠ oldbalanceDest + amount", lambda d: (d["oldbalanceDest"] + d["amount"] - d["newbalanceDest"]).abs() > 0.01),
            quirk("destination balance 0 before and after, though money arrived", lambda d: (d["oldbalanceDest"] == 0) & (d["newbalanceDest"] == 0) & (d["amount"] > 0)),
            quirk("amount exactly 10,000,000 (the most PaySim's fraudster moves at once)", lambda d: d["amount"] == 10_000_000),
            quirk("isFlaggedFraud = 1", lambda d: d["isFlaggedFraud"] == 1),
        ]),
        "",
        "## The payments LedgerGuard would score: TRANSFER with 0 < amount ≤ source balance",
        "",
        "LedgerGuard declines insufficient funds before it scores a payment (D6), so the model only ever sees "
        f"these. They are {len(payments):,} transfers, {len(fraud_s):,} of them fraud "
        f"({pct(len(fraud_s), len(payments))}): the filter keeps {len(fraud_s):,} of {len(fraud_t):,} frauds but "
        f"only {len(genuine_s):,} of {len(genuine_t):,} genuine transfers, because PaySim's genuine balances "
        "are inconsistent (see above).",
        "",
        table(["Scored transfers where …", "Genuine", "Fraud"], [
            scored("all", lambda d: pd.Series(True, index=d.index)),
            scored("amount = source balance (the payment empties the account)", lambda d: d["amount_paise"] == d["from_balance_paise"]),
            scored("destination balance before is 0", lambda d: d["to_balance_paise"] == 0),
            scored("destination never received a transfer in an earlier step", lambda d: d["to_prior_incoming_count"] == 0),
            scored("amount > 200,000", lambda d: d["amount_paise"] > 20_000_000),
        ]),
        "",
        "PaySim's fraudster always empties the account; its genuine customers never send exactly their "
        "balance. In the real world honest customers sometimes do (moving savings, closing an account), "
        "which this data cannot show.",
        "",
        "By the destination's earlier incoming transfers (strictly earlier steps, any amount, either label):",
        "",
        table(["Earlier incoming transfers", "Scored transfers", "Fraud", "Fraud rate"],
              [[b, f"{int(r['size']):,}", f"{int(r['sum']):,}", pct(r["sum"], r["size"])] for b, r in by_prior.iterrows()]),
        "",
        "## Sender history",
        "",
        f"Of {len(first_step):,} distinct TRANSFER senders, {len(earlier_as_origin):,} sent and "
        f"{len(earlier_as_dest):,} received anything in an earlier step ({with_history:,} in total, "
        f"{pct(with_history, len(first_step))}). Sender history features (recent payments, time since the last "
        "one, account age) can be computed by LedgerGuard but cannot be learned from PaySim.",
        "",
        "## Volume over time",
        "",
        "Genuine traffic collapses on days 3–5 and again from step 409 (day 18) on, while fraud continues at "
        "the same pace, so the fraud share of a day jumps. That is why the split keeps days 18–31 as a "
        "separate late test.",
        "",
        table(["Step", "All transactions", "Fraud"],
              [[s, f"{int(per_step.loc[s, 'size']):,}", int(per_step.loc[s, "sum"])]
               for s in range(402, 413) if s in per_step.index]),
        "",
        table(["Day", "All transactions", "Fraud (all types)", "Scored transfers", "Scored fraud", "Fraud share"],
              [[d, f"{int(per_day.loc[d, 'size']):,}", f"{int(per_day.loc[d, 'sum']):,}",
                f"{int(scored_day.loc[d, 'size']):,}", f"{int(scored_day.loc[d, 'sum']):,}",
                pct(scored_day.loc[d, "sum"], scored_day.loc[d, "size"], 1)] for d in per_day.index]),
        "",
        "## Hour of day (step mod 24)",
        "",
        "Fraud is spread evenly over the day; genuine traffic follows a daily cycle, so night hours are "
        "fraud-dense.",
        "",
        table(["Hour", "Scored transfers", "Fraud", "Fraud share"],
              [[h, f"{int(r['size']):,}", int(r["sum"]), pct(r["sum"], r["size"], 1)] for h, r in by_hour.iterrows()]),
        "",
        "## CASH_OUT, for comparison",
        "",
        f"{cash_out['rows'][1]:,} fraudulent CASH_OUTs; {cash_out['scored'][1]:,} of them have 0 < amount ≤ "
        f"source balance and {cash_out['drain'][1]:,} empty the account, the same pattern as TRANSFER fraud. "
        f"Of {cash_out['rows'][0]:,} genuine CASH_OUTs, {cash_out['scored'][0]:,} have 0 < amount ≤ source "
        f"balance and {cash_out['drain'][0]:,} empty the account.",
        "",
        "## Time split",
        "",
        table(["Part", "Steps", "Days"],
              [[p, f"{ranges[p][0]}–{ranges[p][1]}", f"{(ranges[p][0] - 1) // 24 + 1}–{(ranges[p][1] - 1) // 24 + 1}"]
               for p in PARTS]),
        "",
    ]
    markdown = "\n".join(md)
    reports_dir.mkdir(parents=True, exist_ok=True)
    with open(reports_dir / "data_analysis.md", "w", encoding="utf-8", newline="\n") as file:
        file.write(markdown)
    if make_plots:
        from risk_service import plots

        names = {"train": "Train", "validation": "Validation", "test": "Test", "late_test": "Late test"}
        parts = [(names[p], (ranges[p][0] - 1) // 24 + 1, (ranges[p][1] - 1) // 24 + 1) for p in PARTS]
        genuine = (scored_day["size"] - scored_day["sum"]).to_numpy()
        plots.daily_volume(reports_dir / "daily_volume.png", scored_day.index.to_numpy(), genuine,
                           scored_day["sum"].to_numpy(), parts)
    log(f"wrote {reports_dir / 'data_analysis.md'}  [{time.perf_counter() - clock:.1f}s]")
    return markdown


def main(argv=None) -> None:
    parser = argparse.ArgumentParser(description="Analyse the PaySim dataset.")
    parser.add_argument("--data", help=f"path of the PaySim CSV (default: ${config.DATASET_ENV})")
    parser.add_argument("--reports-dir", type=Path, default=config.REPORTS_DIR)
    parser.add_argument("--no-plots", action="store_true")
    args = parser.parse_args(argv)
    sys.stdout.reconfigure(errors="replace")  # a Windows pipe is cp1252; never crash on "≤"
    print(run(config.dataset_path(args.data), args.reports_dir, make_plots=not args.no_plots))


if __name__ == "__main__":
    main()
