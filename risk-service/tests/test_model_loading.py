"""Loading the model bundle: the committed model, its golden examples, and every way a bundle is refused."""

from __future__ import annotations

import hashlib
import json
import shutil
from concurrent.futures import ThreadPoolExecutor

import numpy as np
import pandas as pd
import pytest
import xgboost as xgb
from fastapi.testclient import TestClient

from risk_service import config
from risk_service.app import create_app
from risk_service.features import MODEL_FEATURES, RAW_INPUTS, feature_matrix, features_from_frame
from risk_service.model import (META_FILE, MODEL_FILE, REASON_CODES, ModelLoadError, RiskModel, _reasons,
                                model_version, write_json)
from tests.helpers import COMMITTED_META


def test_the_committed_model_loads(committed_model):
    model_bytes = (config.MODELS_DIR / MODEL_FILE).read_bytes()
    assert committed_model.version == COMMITTED_META["model_version"] == model_version(model_bytes)
    assert committed_model.booster.feature_names == list(MODEL_FEATURES)
    assert committed_model.thresholds.to_json() == COMMITTED_META["thresholds"]


def test_the_committed_model_matches_its_reports(committed_model):
    metrics = json.loads((config.REPORTS_DIR / "metrics.json").read_text(encoding="utf-8"))
    assert metrics["model_version"] == committed_model.version
    assert {k: metrics["thresholds"][k] for k in ("review", "decline")} == committed_model.thresholds.to_json()
    assert metrics["golden_examples"] == COMMITTED_META["golden_examples"]


@pytest.mark.parametrize("example", COMMITTED_META["golden_examples"], ids=lambda e: e["name"])
def test_the_committed_model_still_scores_its_golden_examples(committed_model, example):
    """Fails if a library upgrade or a change to the features silently changes predictions."""
    result = committed_model.score_payment(**{name: example[name] for name in RAW_INPUTS})
    assert result.score == pytest.approx(example["score"], abs=1e-6)
    assert result.band == example["band"]
    assert [reason.code for reason in result.reasons] == example["reason_codes"]


def test_scoring_one_payment_matches_scoring_a_batch(committed_model):
    frame = pd.DataFrame([{name: e[name] for name in RAW_INPUTS} for e in COMMITTED_META["golden_examples"]])
    batch = committed_model.scores(features_from_frame(frame))
    one_by_one = [committed_model.score_payment(**row).score for row in frame.to_dict("records")]
    assert batch.tolist() == one_by_one


def test_concurrent_scoring_gives_the_same_results(committed_model):
    """The service scores on worker threads, so one model must give the same answers from many threads."""
    payments = [{name: e[name] for name in RAW_INPUTS} for e in COMMITTED_META["golden_examples"]] * 200
    sequential = [committed_model.score_payment(**p) for p in payments]
    with ThreadPoolExecutor(max_workers=8) as pool:
        concurrent = list(pool.map(lambda p: committed_model.score_payment(**p), payments))
    assert concurrent == sequential


def test_contributions_add_up_to_the_score(committed_model):
    row = feature_matrix(2_000_000, 4_000_000, 0, 22, 0)
    contributions, bias = committed_model.contributions(row)
    margin = committed_model.booster.predict(committed_model._dmatrix(row), output_margin=True)
    assert contributions.shape == (1, len(MODEL_FEATURES))
    assert contributions.sum() + bias[0] == pytest.approx(float(margin[0]), abs=1e-4)


def test_every_feature_has_its_own_reason_code():
    assert set(REASON_CODES) == set(MODEL_FEATURES)
    assert len(set(REASON_CODES.values())) == len(REASON_CODES)


def test_reasons_are_the_largest_pushes_towards_fraud():
    row = np.array([100.0, 1_000.0, 0.0, 0.1, 3.0, 0.0])
    reasons = _reasons(row, np.array([0.5, -2.0, 0.005, 1.5, 0.2, 0.3]))
    assert [r.code for r in reasons] == ["AMOUNT_TO_SOURCE_BALANCE", "AMOUNT", "DESTINATION_PRIOR_PAYMENTS"]
    assert [r.value for r in reasons] == [0.1, 100, 0]
    assert isinstance(reasons[1].value, int)
    assert [r.contribution for r in reasons] == [1.5, 0.5, 0.3]


def test_small_or_negative_contributions_are_not_reasons():
    reasons = _reasons(np.ones(6), np.array([0.009, -1.0, 0.0, 0.0099, -0.5, 0.02]))
    assert [r.code for r in reasons] == ["DESTINATION_PRIOR_PAYMENTS"]


# --- refused bundles, on a copy of the committed one ---

@pytest.fixture
def bundle(tmp_path):
    for name in (MODEL_FILE, META_FILE):
        shutil.copyfile(config.MODELS_DIR / name, tmp_path / name)
    return tmp_path


def edit_meta(bundle, **changes) -> None:
    meta = json.loads((bundle / META_FILE).read_text(encoding="utf-8"))
    write_json(bundle / META_FILE, {**meta, **changes})


def test_a_copy_of_the_bundle_loads(bundle, committed_model):
    assert RiskModel.load(bundle).version == committed_model.version


@pytest.mark.parametrize("missing", [MODEL_FILE, META_FILE])
def test_an_incomplete_bundle_is_refused(bundle, missing):
    (bundle / missing).unlink()
    with pytest.raises(ModelLoadError, match="missing"):
        RiskModel.load(bundle)


def test_unreadable_metadata_is_refused(bundle):
    (bundle / META_FILE).write_text("{not json", encoding="utf-8")
    with pytest.raises(ModelLoadError, match="not valid JSON"):
        RiskModel.load(bundle)


def test_a_changed_model_file_is_refused(bundle):
    (bundle / MODEL_FILE).write_bytes((bundle / MODEL_FILE).read_bytes() + b" ")
    with pytest.raises(ModelLoadError, match="SHA-256"):
        RiskModel.load(bundle)


def test_a_model_for_other_features_is_refused(bundle):
    edit_meta(bundle, features=list(reversed(MODEL_FEATURES)))
    with pytest.raises(ModelLoadError, match="expects features"):
        RiskModel.load(bundle)


def test_a_model_that_needs_a_leaking_column_is_refused(bundle):
    edit_meta(bundle, features=[*MODEL_FEATURES, "newbalanceDest"])
    with pytest.raises(ModelLoadError, match="leaking"):
        RiskModel.load(bundle)


def test_a_wrong_version_is_refused(bundle):
    edit_meta(bundle, model_version="xgb-000000000000")
    with pytest.raises(ModelLoadError, match="names version"):
        RiskModel.load(bundle)


@pytest.mark.parametrize("thresholds", [{"review": 0.9, "decline": 0.5}, {"review": 0.1},
                                        {"review": "high", "decline": None}])
def test_invalid_thresholds_are_refused(bundle, thresholds):
    edit_meta(bundle, thresholds=thresholds)
    with pytest.raises(ModelLoadError, match="invalid thresholds"):
        RiskModel.load(bundle)


def test_a_model_file_trained_on_other_columns_is_refused(tmp_path):
    x = np.random.default_rng(0).random((50, 6))
    data = xgb.DMatrix(x, label=(x[:, 0] > 0.5).astype(int), feature_names=[f"f{i}" for i in range(6)])
    model_bytes = bytes(xgb.train({"objective": "binary:logistic", "nthread": 1}, data, 2).save_raw("json"))
    (tmp_path / MODEL_FILE).write_bytes(model_bytes)
    write_json(tmp_path / META_FILE, {"model_version": model_version(model_bytes),
                                      "model_sha256": hashlib.sha256(model_bytes).hexdigest(),
                                      "features": list(MODEL_FEATURES),
                                      "thresholds": {"review": 0.1, "decline": 0.9}})
    with pytest.raises(ModelLoadError, match="feature names"):
        RiskModel.load(tmp_path)


def test_the_service_does_not_start_without_a_model(tmp_path):
    with pytest.raises(ModelLoadError):
        with TestClient(create_app(directory=tmp_path)):
            pass


def test_the_service_loads_from_risk_model_dir(bundle, monkeypatch, committed_model):
    monkeypatch.setenv(config.MODEL_DIR_ENV, str(bundle))
    with TestClient(create_app()) as client:
        assert client.get("/health").json()["model"]["version"] == committed_model.version
