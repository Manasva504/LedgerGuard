"""Reproducibility: the same data and seed give byte-identical models, metrics, reports and charts.

The last two tests retrain on the real PaySim CSV and compare with the committed files; they run only
where PAYSIM_CSV is set (never in CI, which has no dataset)."""

from __future__ import annotations

import pytest

from risk_service import analysis, config, paysim, train
from risk_service.features import features_from_frame
from risk_service.model import META_FILE, MODEL_FILE
from risk_service.split import TimeSplit
from tests.helpers import TRAIN_ARGS, quiet

MODEL_FILES = (MODEL_FILE, META_FILE)
REPORT_FILES = ("metrics.json", "results.md", "pr_curve.png", "confusion_matrix.png")


def assert_same_files(actual_dir, expected_dir, names) -> None:
    for name in names:
        assert (actual_dir / name).read_bytes() == (expected_dir / name).read_bytes(), f"{name} differs"


def test_training_twice_gives_identical_files(tmp_path, synthetic_csv, trained):
    train.run(synthetic_csv, tmp_path / "models", tmp_path / "reports", log=quiet, **TRAIN_ARGS)
    assert_same_files(tmp_path / "models", trained.models_dir, MODEL_FILES)
    assert_same_files(tmp_path / "reports", trained.reports_dir, REPORT_FILES)


def test_the_seed_decides_the_model(synthetic_csv):
    """Fixing the seed is what makes reruns identical: another seed gives another model."""
    payments = paysim.scored_payments(paysim.read_transfers(synthetic_csv)[0])
    x, y = features_from_frame(payments), payments["is_fraud"].to_numpy()
    masks = TimeSplit().masks(payments["step"].to_numpy())
    train_rows, val_rows = masks["train"], masks["validation"]

    def model_bytes(seed: int) -> bytes:
        booster, _ = train.fit_xgboost(x[train_rows], y[train_rows], x[val_rows], y[val_rows], seed)
        return bytes(booster.save_raw(raw_format="json"))

    assert model_bytes(config.SEED) == model_bytes(config.SEED)
    assert model_bytes(config.SEED) != model_bytes(config.SEED + 1)


@pytest.mark.dataset
def test_the_committed_model_and_reports_reproduce_from_the_real_dataset(tmp_path):
    train.run(config.dataset_path(), tmp_path / "models", tmp_path / "reports", log=quiet)
    assert_same_files(tmp_path / "models", config.MODELS_DIR, MODEL_FILES)
    assert_same_files(tmp_path / "reports", config.REPORTS_DIR, REPORT_FILES)


@pytest.mark.dataset
def test_the_committed_data_analysis_reproduces_from_the_real_dataset(tmp_path):
    analysis.run(config.dataset_path(), tmp_path, log=quiet)
    assert_same_files(tmp_path, config.REPORTS_DIR, ("data_analysis.md", "daily_volume.png"))
