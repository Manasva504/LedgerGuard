"""Small helpers shared by the tests."""

from __future__ import annotations

import json

from risk_service import config
from risk_service.model import META_FILE

#: How the tests train: everything the real run does, with two stability seeds instead of five.
TRAIN_ARGS = {"make_plots": True, "ablations": True, "stability_seeds": (0, 1)}

#: The committed model's metadata, including the golden examples it was trained to reproduce.
COMMITTED_META = json.loads((config.MODELS_DIR / META_FILE).read_text(encoding="utf-8"))


def quiet(*_args) -> None:
    """A log function that prints nothing."""
