"""A small PaySim-shaped CSV for the tests, so CI never needs the real dataset.

The same 11 columns in the same order, sorted by step, with the patterns the pipeline depends on:
TRANSFER rows among other types (including fraudulent CASH_OUTs, which must be ignored), fraud that
mostly empties the source account into a new, empty account, genuine payments that sometimes empty
theirs too, and rows LedgerGuard would never score (amount above the balance, empty source account).
The numbers are invented; only the shape is PaySim's.

With leaky=True the columns known only after a payment (newbalanceOrig, newbalanceDest, isFlaggedFraud)
give the label away completely, so a test can show that training never reads them.
"""

from __future__ import annotations

from pathlib import Path

import numpy as np
import pandas as pd

COLUMNS = ("step", "type", "amount", "nameOrig", "oldbalanceOrg", "newbalanceOrig",
           "nameDest", "oldbalanceDest", "newbalanceDest", "isFraud", "isFlaggedFraud")
#: 20 days: every part of the default time split, with a short late test (steps 409-480).
LAST_STEP = 480
OTHER_TYPES = ("CASH_OUT", "PAYMENT", "CASH_IN", "DEBIT")


def paysim_frame(seed: int = 0, last_step: int = LAST_STEP, leaky: bool = False) -> pd.DataFrame:
    rng = np.random.default_rng(seed)
    established = [f"C{1_000_000 + i}" for i in range(300)]
    balance_of = {name: round(float(rng.lognormal(10, 1.2)), 2) for name in established}
    fresh = iter(range(50_000_000, 99_999_999))
    senders = iter(range(100_000_000, 999_999_999))
    rows = []

    def established_account() -> str:
        return established[int(rng.integers(len(established)))]

    def add(step, kind, amount, balance, destination, destination_balance, fraud):
        rows.append((step, kind, amount, f"C{next(senders)}", balance, round(max(balance - amount, 0.0), 2),
                     destination, destination_balance, round(destination_balance + amount, 2), int(fraud), 0))

    for step in range(1, last_step + 1):
        night = step % 24 < 6
        for _ in range(int(rng.poisson(10))):
            balance = round(float(rng.lognormal(10.5, 1.0)), 2)
            if rng.random() < (0.25 if night else 0.06):
                # fraud: usually takes everything, usually to an account nobody has paid before
                amount = balance if rng.random() < 0.9 else round(balance * rng.uniform(0.5, 0.95), 2)
                if rng.random() < 0.85:
                    add(step, "TRANSFER", amount, balance, f"C{next(fresh)}", 0.0, True)
                else:
                    destination = established_account()
                    add(step, "TRANSFER", amount, balance, destination, balance_of[destination], True)
                # PaySim's fraudster then cashes out from the receiving account
                add(step, "CASH_OUT", amount, 0.0, f"C{next(fresh)}", 0.0, True)
                continue
            draw = rng.random()
            if draw < 0.02:
                amount = balance                                          # genuine, empties the account
            elif draw < 0.05:
                amount = round(balance * rng.uniform(1.1, 3.0), 2)        # above the balance: never scored
            elif draw < 0.06:
                balance, amount = 0.0, round(float(rng.lognormal(8, 1)), 2)  # empty source: never scored
            else:
                amount = round(balance * rng.beta(2, 5), 2)
            if rng.random() < 0.9:
                destination = established_account()
                add(step, "TRANSFER", amount, balance, destination, balance_of[destination], False)
            else:
                add(step, "TRANSFER", amount, balance, f"C{next(fresh)}", 0.0, False)
        for _ in range(int(rng.poisson(3))):
            balance = round(float(rng.lognormal(10, 1.0)), 2)
            kind = OTHER_TYPES[int(rng.integers(len(OTHER_TYPES)))]
            add(step, kind, round(balance * rng.uniform(0.01, 0.5), 2), balance, f"M{next(fresh)}", 0.0, False)

    frame = pd.DataFrame(rows, columns=list(COLUMNS))
    # Inside a step, PaySim's rows are in no particular order.
    frame = frame.sample(frac=1.0, random_state=seed).sort_values("step", kind="stable").reset_index(drop=True)
    if leaky:
        frame["isFlaggedFraud"] = frame["isFraud"]
        frame["newbalanceOrig"] = frame["isFraud"] * 1_000_000.0
        frame["newbalanceDest"] = -frame["isFraud"].astype(float)
    return frame


def write_paysim_csv(path: Path, seed: int = 0, last_step: int = LAST_STEP, leaky: bool = False) -> Path:
    paysim_frame(seed, last_step, leaky).to_csv(path, index=False, float_format="%.2f", lineterminator="\n")
    return path
