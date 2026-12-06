"""Reading PaySim, and turning it into the payments LedgerGuard would score."""

from __future__ import annotations

import hashlib
from pathlib import Path

import numpy as np
import pandas as pd

from risk_service.features import check_no_leaks

#: Every column of the PaySim CSV, in file order.
ALL_COLUMNS = ("step", "type", "amount", "nameOrig", "oldbalanceOrg", "newbalanceOrig",
               "nameDest", "oldbalanceDest", "newbalanceDest", "isFraud", "isFlaggedFraud")

#: The label column.
LABEL = "isFraud"

#: The only columns training reads. Leaking columns are never even loaded (see features.LEAKING_COLUMNS).
TRAINING_COLUMNS = ("step", "type", "amount", "oldbalanceOrg", "nameDest", "oldbalanceDest", LABEL)
check_no_leaks(column for column in TRAINING_COLUMNS if column != LABEL)

#: The one PaySim type that is a transfer between two customers inside the service, like a LedgerGuard payment.
PAYMENT_TYPE = "TRANSFER"

_DTYPES = {"step": "int32", "type": "str", "amount": "float64", "oldbalanceOrg": "float64",
           "nameDest": "str", "oldbalanceDest": "float64", LABEL: "int8"}


def read_transfers(path: Path, chunksize: int = 1_000_000) -> tuple[pd.DataFrame, int]:
    """The TRANSFER rows of the CSV (training columns only), and the file's total number of rows.

    Reads in chunks and keeps only TRANSFER rows, so it needs a few hundred MB of memory, not several GB.
    """
    parts = []
    total = 0
    for chunk in pd.read_csv(path, usecols=list(TRAINING_COLUMNS), dtype=_DTYPES, chunksize=chunksize):
        total += len(chunk)
        parts.append(chunk[chunk["type"] == PAYMENT_TYPE].drop(columns="type"))
    transfers = pd.concat(parts, ignore_index=True)
    if not transfers["step"].is_monotonic_increasing:
        raise ValueError("PaySim rows are expected in step order")
    return transfers, total


def to_paise(amounts) -> np.ndarray:
    """PaySim amounts (currency units with at most 2 decimals) as whole paise, taking 1 unit as 1 rupee."""
    return np.rint(np.asarray(amounts, dtype=np.float64) * 100).astype(np.int64)


def scored_payments(transfers: pd.DataFrame) -> pd.DataFrame:
    """The transfers LedgerGuard would score: the raw inputs of features.RAW_INPUTS, step and is_fraud.

    to_prior_incoming_count counts every TRANSFER into the same destination in a strictly earlier step,
    of any amount and either label (a payment's label is not known when it is made). Steps are hours
    and rows inside a step are not in time order, so a transfer in the same hour never counts. That can
    only undercount what LedgerGuard would see, never use the future.

    Only rows with 0 < amount <= source balance are kept: LedgerGuard declines insufficient funds before
    it scores (D6), so the model never sees any other payment. The history above is counted before this
    filter, over all transfers: PaySim's genuine transfers that exceed their recorded balance still
    happened in the simulation; their balances are what is inconsistent.
    """
    per_step = (transfers.groupby(["nameDest", "step"], sort=True).size()
                .rename("received").reset_index())
    per_step["prior"] = per_step.groupby("nameDest")["received"].cumsum() - per_step["received"]
    rows = transfers.merge(per_step[["nameDest", "step", "prior"]], on=["nameDest", "step"],
                           how="left", validate="many_to_one")

    step = rows["step"].to_numpy(np.int64)
    payments = pd.DataFrame({
        "step": step,
        "amount_paise": to_paise(rows["amount"]),
        "from_balance_paise": to_paise(rows["oldbalanceOrg"]),
        "to_balance_paise": to_paise(rows["oldbalanceDest"]),
        "hour_of_day": step % 24,  # assumes PaySim's step mod 24 is the local clock hour
        "to_prior_incoming_count": rows["prior"].to_numpy(np.int64),
        # int64, not the file's int8: pandas casts a grouped sum back to int8 when it fits, and then
        # arithmetic such as 100 * count silently overflows
        "is_fraud": rows[LABEL].to_numpy(np.int64),
    })
    scored = (payments["amount_paise"] > 0) & (payments["amount_paise"] <= payments["from_balance_paise"])
    return payments[scored].reset_index(drop=True)


def sha256_of(path: Path) -> str:
    """SHA-256 of a file, to record exactly which dataset a model was trained on."""
    digest = hashlib.sha256()
    with open(path, "rb") as file:
        for block in iter(lambda: file.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()
