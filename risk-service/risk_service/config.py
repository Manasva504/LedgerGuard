"""Settings shared by the data analysis, the training and the service."""

from __future__ import annotations

import os
from pathlib import Path

SERVICE_DIR = Path(__file__).resolve().parent.parent  # risk-service/
MODELS_DIR = SERVICE_DIR / "models"
REPORTS_DIR = SERVICE_DIR / "reports"

#: The one random seed for numpy, scikit-learn and XGBoost.
SEED = 42

#: Threads XGBoost trains with. Fixed, so that a rerun performs exactly the same arithmetic.
TRAIN_THREADS = 4

DATASET_ENV = "PAYSIM_CSV"
MODEL_DIR_ENV = "RISK_MODEL_DIR"
DATASET_URL = "https://www.kaggle.com/datasets/ealaxi/paysim1"


def dataset_path(cli_value: str | None = None) -> Path:
    """The PaySim CSV: the --data option if given, else the PAYSIM_CSV environment variable."""
    value = cli_value or os.environ.get(DATASET_ENV)
    if not value:
        raise SystemExit(
            f"Set {DATASET_ENV} to the path of the PaySim CSV, or pass --data. Download it from "
            f"{DATASET_URL} and keep it outside the repository.")
    path = Path(value)
    if not path.is_file():
        raise SystemExit(f"PaySim CSV not found: {path}")
    return path


def model_dir() -> Path:
    """Where the service loads its model from: RISK_MODEL_DIR if set, else risk-service/models."""
    value = os.environ.get(MODEL_DIR_ENV)
    return Path(value) if value else MODELS_DIR
