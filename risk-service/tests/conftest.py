"""Shared fixtures. Nothing here needs the real PaySim dataset: training runs on a small synthetic CSV,
and the API tests use the committed model. Tests marked `dataset` run only when PAYSIM_CSV is set."""

from __future__ import annotations

import os
from pathlib import Path
from types import SimpleNamespace

import pytest
from fastapi.testclient import TestClient

from risk_service import config, train
from risk_service.app import create_app
from risk_service.model import RiskModel
from tests.helpers import TRAIN_ARGS, quiet
from tests.synthetic import write_paysim_csv


def pytest_collection_modifyitems(items):
    if os.environ.get(config.DATASET_ENV):
        return
    skip = pytest.mark.skip(reason=f"needs the real PaySim CSV: set {config.DATASET_ENV} to run it")
    for item in items:
        if "dataset" in item.keywords:
            item.add_marker(skip)


@pytest.fixture(scope="session")
def synthetic_csv(tmp_path_factory) -> Path:
    return write_paysim_csv(tmp_path_factory.mktemp("data") / "paysim-synthetic.csv")


@pytest.fixture(scope="session")
def trained(tmp_path_factory, synthetic_csv) -> SimpleNamespace:
    """One full training run on the synthetic CSV: model bundle, reports and metrics."""
    root = tmp_path_factory.mktemp("trained")
    metrics = train.run(synthetic_csv, root / "models", root / "reports", log=quiet, **TRAIN_ARGS)
    return SimpleNamespace(models_dir=root / "models", reports_dir=root / "reports", metrics=metrics)


@pytest.fixture(scope="session")
def committed_model() -> RiskModel:
    """The model in risk-service/models, the one the service ships with."""
    return RiskModel.load(config.MODELS_DIR)


@pytest.fixture
def client(committed_model):
    with TestClient(create_app(model=committed_model)) as test_client:
        yield test_client
