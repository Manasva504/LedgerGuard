"""Feature computation: one definition for training and serving, and only facts known before a payment."""

from __future__ import annotations

import numpy as np
import pandas as pd
import pytest

from risk_service import paysim
from risk_service.features import MODEL_FEATURES, RAW_INPUTS, feature_matrix, features_from_frame

VALID = {"amount_paise": 2_500, "from_balance_paise": 10_000, "to_balance_paise": 0, "hour_of_day": 3,
         "to_prior_incoming_count": 0}


def test_one_payment_gives_one_row_in_model_feature_order():
    row = feature_matrix(**VALID)
    assert row.shape == (1, len(MODEL_FEATURES))
    assert row.dtype == np.float64
    assert dict(zip(MODEL_FEATURES, row[0].tolist())) == {
        "amount_paise": 2500.0, "from_balance_paise": 10000.0, "to_balance_paise": 0.0,
        "amount_to_from_balance": 0.25, "hour_of_day": 3.0, "to_prior_incoming_count": 0.0}


def test_emptying_the_account_gives_a_ratio_of_one():
    row = feature_matrix(**{**VALID, "amount_paise": 10_000})
    assert row[0, MODEL_FEATURES.index("amount_to_from_balance")] == 1.0


def test_arrays_give_one_row_per_payment():
    matrix = feature_matrix(np.array([1, 50]), np.array([2, 100]), np.array([0, 7]), np.array([0, 23]),
                            np.array([0, 9]))
    assert matrix.shape == (2, len(MODEL_FEATURES))
    assert matrix[:, MODEL_FEATURES.index("amount_to_from_balance")].tolist() == [0.5, 0.5]


@pytest.mark.parametrize("change, message", [
    ({"amount_paise": 0}, "at least 1"),
    ({"amount_paise": 10_001}, "must not exceed from_balance_paise"),
    ({"to_balance_paise": -1}, "must not be negative"),
    ({"hour_of_day": 24}, "from 0 to 23"),
    ({"hour_of_day": -1}, "from 0 to 23"),
    ({"to_prior_incoming_count": -1}, "must not be negative"),
])
def test_refuses_payments_the_model_must_never_score(change, message):
    with pytest.raises(ValueError, match=message):
        feature_matrix(**{**VALID, **change})


@pytest.mark.parametrize("value", [2_500.0, np.float64(2_500), True, "2500", None])
def test_refuses_anything_but_whole_numbers(value):
    with pytest.raises(TypeError, match="whole numbers"):
        feature_matrix(**{**VALID, "amount_paise": value})


def test_refuses_inputs_of_different_lengths():
    with pytest.raises(ValueError, match="same length"):
        feature_matrix([1, 2], [5, 5], [0], [1, 1], [0, 0])


def test_training_and_serving_compute_identical_features():
    frame = pd.DataFrame({
        "amount_paise": [2_500, 10_000, 1], "from_balance_paise": [10_000, 10_000, 3],
        "to_balance_paise": [0, 55, 9], "hour_of_day": [3, 0, 23], "to_prior_incoming_count": [0, 4, 1],
        "newbalanceOrig": [7, 8, 9], "is_fraud": [1, 0, 0],  # other columns are ignored
    })
    one_at_a_time = np.vstack([feature_matrix(*(int(frame[name][i]) for name in RAW_INPUTS))
                               for i in range(len(frame))])
    np.testing.assert_array_equal(features_from_frame(frame), one_at_a_time)
    np.testing.assert_array_equal(features_from_frame(frame), features_from_frame(frame[list(RAW_INPUTS)]))


# --- from PaySim rows to the raw inputs ---

def transfers(*rows) -> pd.DataFrame:
    """TRANSFER rows as read_transfers returns them: (step, amount, oldbalanceOrg, nameDest, oldbalanceDest, isFraud)."""
    return pd.DataFrame(rows, columns=["step", "amount", "oldbalanceOrg", "nameDest", "oldbalanceDest", "isFraud"])


def test_prior_incoming_count_uses_only_earlier_steps():
    payments = paysim.scored_payments(transfers(
        (1, 10.0, 100.0, "C1", 0.0, 0),
        (1, 10.0, 100.0, "C1", 0.0, 1),   # same hour as the row above: neither counts the other
        (2, 500.0, 100.0, "C1", 0.0, 0),  # above the balance: never scored, but it happened, so it counts
        (3, 10.0, 100.0, "C1", 0.0, 0),
        (3, 10.0, 100.0, "C2", 0.0, 0),
    ))
    assert payments["step"].tolist() == [1, 1, 3, 3]
    assert payments["to_prior_incoming_count"].tolist() == [0, 0, 3, 0]


def test_later_transfers_never_change_earlier_features(synthetic_csv):
    every, _ = paysim.read_transfers(synthetic_csv)
    full = paysim.scored_payments(every)
    early = paysim.scored_payments(every[every["step"] <= 300])
    pd.testing.assert_frame_equal(full[full["step"] <= 300].reset_index(drop=True), early)


def test_only_payments_within_the_balance_are_scored():
    payments = paysim.scored_payments(transfers(
        (1, 0.0, 100.0, "C1", 0.0, 0),     # nothing moves
        (1, 100.01, 100.0, "C1", 0.0, 0),  # above the balance: LedgerGuard declines it before scoring
        (1, 5.0, 0.0, "C1", 0.0, 0),       # empty source account
        (1, 100.0, 100.0, "C1", 0.0, 1),   # exactly the balance: scored
    ))
    assert payments[["amount_paise", "from_balance_paise", "is_fraud"]].values.tolist() == [[10_000, 10_000, 1]]


def test_hour_of_day_is_the_step_modulo_24():
    payments = paysim.scored_payments(transfers((23, 1.0, 9.0, "C1", 0.0, 0), (24, 1.0, 9.0, "C1", 0.0, 0),
                                                (25, 1.0, 9.0, "C1", 0.0, 0)))
    assert payments["hour_of_day"].tolist() == [23, 0, 1]


def test_amounts_become_whole_paise():
    assert paysim.to_paise([0.29, 1_234.56, 0.0, 92_445_516.64]).tolist() == [29, 123_456, 0, 9_244_551_664]


def test_reading_keeps_only_transfers(synthetic_csv):
    raw = pd.read_csv(synthetic_csv)
    read, total = paysim.read_transfers(synthetic_csv)
    assert total == len(raw)
    assert len(read) == (raw["type"] == "TRANSFER").sum()
    assert int(read["isFraud"].sum()) == int(raw.loc[raw["type"] == "TRANSFER", "isFraud"].sum())
    assert (raw.loc[raw["type"] == "CASH_OUT", "isFraud"] == 1).any()  # fraud of other types is left out


def test_reading_in_chunks_changes_nothing(synthetic_csv):
    pd.testing.assert_frame_equal(paysim.read_transfers(synthetic_csv, chunksize=997)[0],
                                  paysim.read_transfers(synthetic_csv)[0])
