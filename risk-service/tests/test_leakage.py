"""No column known only after a payment (or the label) can reach the model: not when reading the data,
not as a feature, not in a model bundle, not through the API."""

from __future__ import annotations

import numpy as np
import pandas as pd
import pytest

from risk_service import paysim, train
from risk_service.features import LEAKING_COLUMNS, MODEL_FEATURES, RAW_INPUTS, check_no_leaks, leaking
from risk_service.model import MODEL_FILE
from tests.helpers import quiet
from tests.synthetic import write_paysim_csv


@pytest.mark.parametrize("name", [
    "newbalanceOrig", "newbalanceDest", "isFlaggedFraud", "isFraud",                 # PaySim's own names
    "new_balance_orig", "NEWBALANCEDEST", "newbalanceDest_log", "delta_newbalanceOrig",  # renamed or derived
    "is_fraud", "is-flagged-fraud",
])
def test_leaking_names_are_refused(name):
    assert leaking([name]) == [name]
    with pytest.raises(ValueError, match="leaking"):
        check_no_leaks([name])


@pytest.mark.parametrize("name", ["oldbalanceOrg", "oldbalanceDest", "amount", "step", "nameDest", *MODEL_FEATURES])
def test_facts_known_before_the_payment_are_allowed(name):
    assert leaking([name]) == []


def test_no_feature_raw_input_or_training_column_leaks():
    assert leaking(MODEL_FEATURES) == []
    assert leaking(RAW_INPUTS) == []
    assert leaking(c for c in paysim.TRAINING_COLUMNS if c != paysim.LABEL) == []
    # every leaking column except the label is never even loaded
    assert not (set(LEAKING_COLUMNS) - {paysim.LABEL}) & set(paysim.TRAINING_COLUMNS)


def test_reading_never_loads_a_leaking_column(synthetic_csv):
    read, _ = paysim.read_transfers(synthetic_csv)
    assert set(read.columns) == set(paysim.TRAINING_COLUMNS) - {"type"}
    assert leaking(set(read.columns) - {paysim.LABEL}) == []


def test_training_refuses_a_leaking_feature_name():
    x = np.zeros((4, 1))
    y = np.array([0, 1, 0, 1])
    with pytest.raises(ValueError, match="leaking"):
        train.fit_xgboost(x, y, x, y, seed=0, feature_names=("newbalanceDest",))


def test_columns_that_give_the_label_away_cannot_change_the_model(tmp_path, trained):
    leaky_csv = write_paysim_csv(tmp_path / "leaky.csv", leaky=True)
    raw = pd.read_csv(leaky_csv)
    assert (raw["isFlaggedFraud"] == raw["isFraud"]).all()  # a model that read them would be perfect

    metrics = train.run(leaky_csv, tmp_path / "models", tmp_path / "reports", make_plots=False,
                        ablations=False, stability_seeds=(), log=quiet)

    assert (tmp_path / "models" / MODEL_FILE).read_bytes() == (trained.models_dir / MODEL_FILE).read_bytes()
    assert metrics["models"] == trained.metrics["models"]
    assert metrics["models"]["xgboost"]["test"]["pr_auc"] < 0.99  # far from what the leak would allow
