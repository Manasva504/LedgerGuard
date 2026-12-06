"""The whole pipeline end to end on the synthetic CSV: what training writes, and the data analysis."""

from __future__ import annotations

import json

import numpy as np
import pytest

from risk_service import analysis, config
from risk_service.features import MODEL_FEATURES
from risk_service.model import META_FILE, RiskModel
from tests.helpers import quiet


def test_training_writes_a_loadable_bundle_and_every_report(trained):
    model = RiskModel.load(trained.models_dir)
    assert model.version == trained.metrics["model_version"]
    for name in ("metrics.json", "results.md", "pr_curve.png", "confusion_matrix.png"):
        assert (trained.reports_dir / name).stat().st_size > 0, name
    assert json.loads((trained.reports_dir / "metrics.json").read_text(encoding="utf-8")) == \
        json.loads(json.dumps(trained.metrics))


def test_the_bundle_records_how_it_was_made(trained):
    meta = json.loads((trained.models_dir / META_FILE).read_text(encoding="utf-8"))
    assert meta["features"] == list(MODEL_FEATURES)
    assert meta["thresholds"] == {k: trained.metrics["thresholds"][k] for k in ("review", "decline")}
    assert meta["xgboost"]["seed"] == config.SEED
    assert meta["trained_on"]["dataset"] == "paysim-synthetic.csv"  # the file name only, never a local path
    assert meta["golden_examples"] == trained.metrics["golden_examples"]


def test_the_reloaded_model_reproduces_the_golden_examples(trained):
    model = RiskModel.load(trained.models_dir)
    for example in trained.metrics["golden_examples"]:
        payment = {k: example[k] for k in ("amount_paise", "from_balance_paise", "to_balance_paise",
                                           "hour_of_day", "to_prior_incoming_count")}
        assert model.score_payment(**payment).score == example["score"]


def test_metrics_cover_baselines_ablations_and_seeds(trained):
    m = trained.metrics
    assert set(m["models"]) == {"rule", "logistic_regression", "xgboost"}
    for model in m["models"].values():
        assert set(model) == {"validation", "test", "late_test"}
        assert model["test"]["pr_auc"] > model["test"]["fraud_rate"]  # better than random scores
    assert [row["name"] for row in m["ablations"]][0] == "all features (served model)"
    assert len(m["ablations"]) == 4
    assert [run["name"] for run in m["seed_stability"]["runs"]] == ["seed 0", "seed 1"]
    assert set(m["tradeoffs"]) == {"served model", "without source-balance features"}
    assert "accuracy" not in json.dumps(m)


def test_results_report_every_section(trained):
    text = (trained.reports_dir / "results.md").read_text(encoding="utf-8")
    for heading in ("## Data and time split", "## Ranking quality", "## Thresholds (D8)",
                    "## What the thresholds do", "## Decision matrices", "## Baselines",
                    "## Decline precision at realistic fraud rates", "## Trade-offs", "## Ablations",
                    "## Seed stability", "## Golden examples"):
        assert heading in text


def test_data_analysis_runs_on_paysim_shaped_data(tmp_path, synthetic_csv):
    markdown = analysis.run(synthetic_csv, tmp_path, make_plots=True, log=quiet)
    assert (tmp_path / "data_analysis.md").read_text(encoding="utf-8") == markdown
    assert (tmp_path / "daily_volume.png").stat().st_size > 0
    assert "TRANSFER" in markdown


def test_percentages_of_small_integer_counts_are_right():
    # pandas returns a grouped count as int8 when it fits; 100 * np.int8(42) would overflow
    assert analysis.pct(np.int8(42), np.int8(120), 1) == "35.0%"
    assert analysis.pct(5, 0) == "–"


def test_the_dataset_path_comes_from_the_environment(monkeypatch, tmp_path):
    monkeypatch.delenv(config.DATASET_ENV, raising=False)
    with pytest.raises(SystemExit, match="kaggle.com/datasets/ealaxi/paysim1"):
        config.dataset_path()
    monkeypatch.setenv(config.DATASET_ENV, str(tmp_path / "missing.csv"))
    with pytest.raises(SystemExit, match="not found"):
        config.dataset_path()
    present = tmp_path / "paysim.csv"
    present.write_text("step\n", encoding="utf-8")
    monkeypatch.setenv(config.DATASET_ENV, str(present))
    assert config.dataset_path() == present
