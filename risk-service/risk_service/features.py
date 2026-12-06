"""The model's features: the one definition that both training and POST /score use.

Every feature is known before a payment moves money (D6). LedgerGuard sends five raw facts about a
payment, all read inside the payment's transaction; this module derives the rest. Because training
and serving call the same function, they cannot compute a feature differently.
"""

from __future__ import annotations

import re
from collections.abc import Iterable

import numpy as np

#: What LedgerGuard sends for one payment, in this order.
RAW_INPUTS = (
    "amount_paise",             # the payment's amount
    "from_balance_paise",       # source balance before the payment, from the locked accounts row
    "to_balance_paise",         # destination balance before the payment, from the locked accounts row
    "hour_of_day",              # local hour (Asia/Kolkata) of the payment, 0-23
    "to_prior_incoming_count",  # POSTED payments into the destination before this one
)

#: The model's input columns, in order.
MODEL_FEATURES = (
    "amount_paise",
    "from_balance_paise",
    "to_balance_paise",
    "amount_to_from_balance",   # amount / source balance: 1.0 means the payment empties the account
    "hour_of_day",
    "to_prior_incoming_count",
)

#: PaySim columns that must never become features: known only after the transaction, or the label.
LEAKING_COLUMNS = ("newbalanceOrig", "newbalanceDest", "isFlaggedFraud", "isFraud")

# A name is refused if, ignoring case and punctuation, it contains one of these. That also catches
# renamed or derived columns such as "new_balance_orig", "newbalanceDest_log" or "is_fraud".
_LEAK_STEMS = ("newbalance", "isflaggedfraud", "isfraud")


def leaking(names: Iterable[str]) -> list[str]:
    """The names among `names` that are, or are derived from, a leaking column."""
    return [name for name in names
            if any(stem in re.sub(r"[^a-z0-9]", "", name.lower()) for stem in _LEAK_STEMS)]


def check_no_leaks(names: Iterable[str]) -> None:
    """Raises ValueError if any name is, or is derived from, a leaking column."""
    bad = leaking(names)
    if bad:
        raise ValueError(f"leaking columns cannot be used as features: {', '.join(bad)}")


check_no_leaks(RAW_INPUTS)
check_no_leaks(MODEL_FEATURES)


def feature_matrix(amount_paise, from_balance_paise, to_balance_paise, hour_of_day,
                   to_prior_incoming_count) -> np.ndarray:
    """The model's input rows, as float64 columns in MODEL_FEATURES order.

    Takes the RAW_INPUTS, each a whole number or an array of whole numbers of the same length. Refuses
    rows the model must never score: the amount must be from 1 paisa up to the source balance, because
    LedgerGuard declines insufficient funds before it scores a payment (D6).
    """
    amount = _whole_numbers(amount_paise, "amount_paise")
    from_balance = _whole_numbers(from_balance_paise, "from_balance_paise")
    to_balance = _whole_numbers(to_balance_paise, "to_balance_paise")
    hour = _whole_numbers(hour_of_day, "hour_of_day")
    prior = _whole_numbers(to_prior_incoming_count, "to_prior_incoming_count")
    if len({len(amount), len(from_balance), len(to_balance), len(hour), len(prior)}) != 1:
        raise ValueError("the raw inputs must have the same length")
    if np.any(amount < 1):
        raise ValueError("amount_paise must be at least 1")
    if np.any(amount > from_balance):
        raise ValueError("amount_paise must not exceed from_balance_paise")
    if np.any(to_balance < 0):
        raise ValueError("to_balance_paise must not be negative")
    if np.any((hour < 0) | (hour > 23)):
        raise ValueError("hour_of_day must be from 0 to 23")
    if np.any(prior < 0):
        raise ValueError("to_prior_incoming_count must not be negative")

    ratio = amount / from_balance  # float64; from_balance >= amount >= 1, so in (0, 1]
    return np.column_stack([amount, from_balance, to_balance, ratio, hour, prior]).astype(np.float64)


def features_from_frame(frame) -> np.ndarray:
    """feature_matrix() for a table that has the RAW_INPUTS columns. Every other column is ignored."""
    return feature_matrix(*(frame[name].to_numpy() for name in RAW_INPUTS))


def _whole_numbers(values, name: str) -> np.ndarray:
    array = np.asarray(values)
    if array.dtype == np.bool_ or not np.issubdtype(array.dtype, np.integer):
        raise TypeError(f"{name} must be whole numbers, not {array.dtype}")
    return array.astype(np.int64).reshape(-1)
