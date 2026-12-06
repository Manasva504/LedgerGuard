"""The model bundle: an XGBoost model file plus a metadata file with its thresholds.

Loading checks that the two files belong together and that the model expects exactly the features this
code computes, so a stale or tampered model refuses to load instead of scoring wrongly.
"""

from __future__ import annotations

import hashlib
import json
from dataclasses import dataclass
from pathlib import Path

import numpy as np
import xgboost as xgb

from risk_service.features import MODEL_FEATURES, check_no_leaks, feature_matrix
from risk_service.thresholds import Thresholds

MODEL_FILE = "fraud-model.json"
META_FILE = "fraud-model.meta.json"

#: One reason code per feature. Each names the feature, not a direction: a feature can raise the risk at
#: either end of its range, and the value returned with the code shows which end it was.
REASON_CODES = {
    "amount_paise": "AMOUNT",
    "from_balance_paise": "SOURCE_BALANCE",
    "to_balance_paise": "DESTINATION_BALANCE",
    "amount_to_from_balance": "AMOUNT_TO_SOURCE_BALANCE",
    "hour_of_day": "HOUR_OF_DAY",
    "to_prior_incoming_count": "DESTINATION_PRIOR_PAYMENTS",
}
MAX_REASONS = 3
#: Contributions are in log-odds; smaller pushes towards fraud are noise, not reasons.
MIN_CONTRIBUTION = 0.01

_INTEGER_FEATURES = frozenset(MODEL_FEATURES) - {"amount_to_from_balance"}


class ModelLoadError(Exception):
    """The model bundle is missing, incomplete, inconsistent or incompatible with this code."""


@dataclass(frozen=True)
class Reason:
    code: str
    value: int | float
    contribution: float

    def to_json(self) -> dict:
        return {"code": self.code, "value": self.value, "contribution": self.contribution}


@dataclass(frozen=True)
class Score:
    score: float
    band: str
    reasons: tuple[Reason, ...]


def model_version(model_bytes: bytes) -> str:
    """"xgb-" and the first 12 hex digits of the model file's SHA-256: every score traces to exact bytes."""
    return "xgb-" + hashlib.sha256(model_bytes).hexdigest()[:12]


def save_bundle(directory: Path, booster: xgb.Booster, thresholds: Thresholds, metadata: dict) -> str:
    """Writes the model file and its metadata file; returns the model version."""
    if tuple(booster.feature_names or ()) != MODEL_FEATURES:
        raise ValueError("the booster must be trained on MODEL_FEATURES, in order")
    directory.mkdir(parents=True, exist_ok=True)
    # The raw JSON bytes, written as they are: no newline translation, so the hash is the same on every OS.
    model_bytes = bytes(booster.save_raw(raw_format="json"))
    (directory / MODEL_FILE).write_bytes(model_bytes)
    version = model_version(model_bytes)
    meta = {
        "model_version": version,
        "model_file": MODEL_FILE,
        "model_sha256": hashlib.sha256(model_bytes).hexdigest(),
        "features": list(MODEL_FEATURES),
        "thresholds": thresholds.to_json(),
        **metadata,
    }
    write_json(directory / META_FILE, meta)
    return version


class RiskModel:
    """A loaded model bundle, ready to score payments."""

    def __init__(self, booster: xgb.Booster, thresholds: Thresholds, version: str, metadata: dict):
        self.booster = booster
        self.thresholds = thresholds
        self.version = version
        self.metadata = metadata

    @classmethod
    def load(cls, directory: Path) -> RiskModel:
        directory = Path(directory)
        try:
            meta = json.loads((directory / META_FILE).read_text(encoding="utf-8"))
            model_bytes = (directory / MODEL_FILE).read_bytes()
        except FileNotFoundError as e:
            raise ModelLoadError(f"model bundle incomplete: {e.filename} is missing") from e
        except json.JSONDecodeError as e:
            raise ModelLoadError(f"{META_FILE} is not valid JSON") from e

        features = tuple(meta.get("features", ()))
        try:
            check_no_leaks(features)
        except ValueError as e:
            raise ModelLoadError(str(e)) from e
        if features != MODEL_FEATURES:
            raise ModelLoadError(f"the model expects features {list(features)}, "
                                 f"but this code computes {list(MODEL_FEATURES)}")
        if hashlib.sha256(model_bytes).hexdigest() != meta.get("model_sha256"):
            raise ModelLoadError(f"{MODEL_FILE} does not match the SHA-256 recorded in {META_FILE}")
        version = model_version(model_bytes)
        if meta.get("model_version") != version:
            raise ModelLoadError(f"{META_FILE} names version {meta.get('model_version')}, the file is {version}")
        try:
            thresholds = Thresholds(**meta["thresholds"])
        except (KeyError, TypeError, ValueError) as e:
            raise ModelLoadError(f"invalid thresholds in {META_FILE}: {e}") from e

        booster = xgb.Booster()
        booster.load_model(bytearray(model_bytes))
        if tuple(booster.feature_names or ()) != MODEL_FEATURES:
            raise ModelLoadError("the model file's feature names do not match MODEL_FEATURES")
        # Scoring is one row at a time: a single thread avoids thread start-up on every call.
        booster.set_param({"nthread": 1})
        return cls(booster, thresholds, version, meta)

    def scores(self, matrix: np.ndarray) -> np.ndarray:
        """Fraud scores for rows of features.feature_matrix(). Training reports its metrics with this
        same method, on the saved and reloaded model, so they are the served model's numbers."""
        return self.booster.predict(self._dmatrix(matrix)).astype(np.float64)

    def contributions(self, matrix: np.ndarray) -> tuple[np.ndarray, np.ndarray]:
        """Each feature's contribution (TreeSHAP, in log-odds) and the bias, per row. For every row,
        the contributions plus the bias add up to the log-odds of its score."""
        values = self.booster.predict(self._dmatrix(matrix), pred_contribs=True).astype(np.float64)
        return values[:, :-1], values[:, -1]

    def score_payment(self, amount_paise: int, from_balance_paise: int, to_balance_paise: int,
                      hour_of_day: int, to_prior_incoming_count: int) -> Score:
        """Scores one payment from LedgerGuard's raw facts (see features.RAW_INPUTS)."""
        row = feature_matrix(amount_paise, from_balance_paise, to_balance_paise, hour_of_day,
                             to_prior_incoming_count)
        score = float(self.scores(row)[0])
        contributions, _ = self.contributions(row)
        return Score(score=score, band=self.thresholds.band(score),
                     reasons=_reasons(row[0], contributions[0]))

    def _dmatrix(self, matrix: np.ndarray) -> xgb.DMatrix:
        return xgb.DMatrix(np.asarray(matrix, dtype=np.float64), feature_names=list(MODEL_FEATURES))


def _reasons(row: np.ndarray, contributions: np.ndarray) -> tuple[Reason, ...]:
    """The features that pushed hardest towards fraud: positive contributions, largest first."""
    order = sorted(range(len(MODEL_FEATURES)), key=lambda i: (-contributions[i], i))
    reasons = []
    for i in order[:MAX_REASONS]:
        if contributions[i] < MIN_CONTRIBUTION:
            break
        name = MODEL_FEATURES[i]
        value = int(row[i]) if name in _INTEGER_FEATURES else round(float(row[i]), 6)
        reasons.append(Reason(REASON_CODES[name], value, round(float(contributions[i]), 4)))
    return tuple(reasons)


def write_json(path: Path, content) -> None:
    """Pretty JSON with LF line endings on every OS, so reruns and platforms produce identical files."""
    with open(path, "w", encoding="utf-8", newline="\n") as file:
        json.dump(content, file, indent=2, ensure_ascii=False)
        file.write("\n")
