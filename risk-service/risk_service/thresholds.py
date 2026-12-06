"""The DECLINE threshold and the REVIEW band (D8), chosen on validation data only.

A payment scoring at least `decline` is declined, at least `review` goes to review, anything lower is
allowed. Both thresholds belong to one model version and ship in its metadata file.
"""

from __future__ import annotations

from dataclasses import dataclass

import numpy as np

ALLOW, REVIEW, DECLINE = "ALLOW", "REVIEW", "DECLINE"
BANDS = (ALLOW, REVIEW, DECLINE)

#: Defaults: DECLINE needs 99% precision on validation, over at least 20 declined payments;
#: the REVIEW band holds about 1% of payments.
DECLINE_MIN_PRECISION = 0.99
DECLINE_MIN_FLAGGED = 20
REVIEW_SHARE = 0.01


@dataclass(frozen=True)
class Thresholds:
    """`decline` is None when no score reached the precision target: then nothing is declined."""

    review: float
    decline: float | None

    def __post_init__(self) -> None:
        if not 0.0 <= self.review <= 1.0:
            raise ValueError("review must be between 0 and 1")
        if self.decline is not None and not self.review <= self.decline <= 1.0:
            raise ValueError("decline must be between review and 1")

    def band(self, score: float) -> str:
        if self.decline is not None and score >= self.decline:
            return DECLINE
        return REVIEW if score >= self.review else ALLOW

    def bands(self, scores) -> np.ndarray:
        scores = np.asarray(scores, dtype=np.float64)
        declined = np.zeros(scores.shape, dtype=bool) if self.decline is None else scores >= self.decline
        return np.where(declined, DECLINE, np.where(scores >= self.review, REVIEW, ALLOW))

    def to_json(self) -> dict:
        return {"review": self.review, "decline": self.decline}


def decline_threshold(y_true, scores, min_precision: float = DECLINE_MIN_PRECISION,
                      min_flagged: int = DECLINE_MIN_FLAGGED) -> float | None:
    """The threshold that catches the most fraud while its precision (fraud among the payments at or above
    it) stays at least `min_precision`, flagging at least `min_flagged` payments so that one lucky point
    cannot set it. Of the thresholds that catch that much fraud, the highest: going lower would only add
    genuine payments. None if no threshold qualifies. Precision is not monotonic in the threshold, so
    every candidate is checked.
    """
    y, s = _sorted_descending(y_true, scores)
    if s.size == 0:
        return None
    flagged = np.arange(1, s.size + 1)
    caught = np.cumsum(y)
    precision = caught / flagged
    # A threshold equal to s[i] flags every payment tied with s[i], so only the last of each run counts.
    end_of_tie = np.r_[s[1:] != s[:-1], True]
    ok = np.flatnonzero(end_of_tie & (flagged >= min_flagged) & (precision >= min_precision))
    if ok.size == 0:
        return None
    most = ok[caught[ok] == caught[ok].max()]
    return float(s[most[0]])  # the first of them in descending order: the highest threshold


def review_threshold(scores, decline: float | None, share: float = REVIEW_SHARE) -> float:
    """The score below `decline` such that [review, decline) holds the share of payments closest to
    `share`. On a tie it picks the smaller band. Returns `decline` (an empty band) if nothing scores
    below it.
    """
    s = np.asarray(scores, dtype=np.float64)
    target = share * s.size
    below = np.sort(s if decline is None else s[s < decline])[::-1]
    if below.size == 0:
        return 1.0 if decline is None else decline
    end_of_tie = np.r_[below[1:] != below[:-1], True]
    in_band = np.arange(1, below.size + 1)[end_of_tie]
    candidates = below[end_of_tie]
    return float(candidates[int(np.argmin(np.abs(in_band - target)))])


def choose(y_true, scores, min_precision: float = DECLINE_MIN_PRECISION,
           min_flagged: int = DECLINE_MIN_FLAGGED, review_share: float = REVIEW_SHARE) -> Thresholds:
    """Both thresholds from validation labels and scores."""
    decline = decline_threshold(y_true, scores, min_precision, min_flagged)
    return Thresholds(review=review_threshold(scores, decline, review_share), decline=decline)


def _sorted_descending(y_true, scores) -> tuple[np.ndarray, np.ndarray]:
    y = np.asarray(y_true, dtype=np.int64)
    s = np.asarray(scores, dtype=np.float64)
    if y.shape != s.shape:
        raise ValueError("labels and scores must have the same length")
    order = np.argsort(-s, kind="stable")
    return y[order], s[order]
