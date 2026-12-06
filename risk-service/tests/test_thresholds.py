"""Choosing the DECLINE threshold and the REVIEW band (D8)."""

from __future__ import annotations

import numpy as np
import pytest

from risk_service.thresholds import Thresholds, choose, decline_threshold, review_threshold

SCORES = np.linspace(1.0, 0.0, 100)  # distinct and descending: position i is the (i+1)-th highest


def test_decline_catches_the_most_fraud_at_the_precision_target():
    y = [1] * 30 + [0] + [1] * 5 + [0] * 64
    assert decline_threshold(y, SCORES, 0.99, 20) == SCORES[29]  # 30/30 flagged are fraud
    assert decline_threshold(y, SCORES, 0.97, 20) == SCORES[35]  # 35/36 = 97.2% catches five more


def test_decline_never_goes_lower_without_catching_more_fraud():
    y = [1] * 25 + [0] * 75
    # 25/26 = 96.2% still meets 95%, but declining the 26th payment would catch no more fraud
    assert decline_threshold(y, SCORES, 0.95, 20) == SCORES[24]


def test_decline_needs_a_minimum_number_of_declines():
    y = [1] * 10 + [0] * 90
    assert decline_threshold(y, SCORES, 0.99, 20) is None
    assert decline_threshold(y, SCORES, 0.99, 10) == SCORES[9]


def test_tied_scores_are_declined_together():
    y = [1] * 20 + [0] + [1] * 20 + [0] * 59
    scores = [0.9] * 21 + np.linspace(0.8, 0.0, 79).tolist()  # 20 fraud and 1 genuine share the top score
    assert decline_threshold(y, scores, 0.99, 20) is None  # no threshold can separate the tie
    assert decline_threshold(y, scores, 0.95, 20) == scores[40]  # 40/41


def test_review_band_holds_the_requested_share():
    y = np.r_[np.ones(50), np.zeros(950)]
    scores = np.linspace(1.0, 0.0, 1000)
    chosen = choose(y, scores)
    assert chosen.decline == scores[49]
    assert chosen.review == scores[59]
    bands = chosen.bands(scores)
    assert [(bands == band).sum() for band in ("DECLINE", "REVIEW", "ALLOW")] == [50, 10, 940]


def test_review_ties_pick_the_smaller_band():
    scores = [0.9] * 5 + [0.5] * 10 + [0.1] * 85  # bands of 5 or 15 are equally far from 10
    assert review_threshold(scores, decline=None, share=0.10) == 0.9


def test_band_boundaries():
    t = Thresholds(review=0.2, decline=0.9)
    assert [t.band(s) for s in (0.0, 0.1999, 0.2, 0.8999, 0.9, 1.0)] == \
        ["ALLOW", "ALLOW", "REVIEW", "REVIEW", "DECLINE", "DECLINE"]
    assert t.bands([0.0, 0.2, 0.9]).tolist() == ["ALLOW", "REVIEW", "DECLINE"]


def test_without_a_decline_threshold_nothing_is_declined():
    t = Thresholds(review=0.5, decline=None)
    assert t.band(1.0) == "REVIEW"
    assert t.bands([1.0, 0.1]).tolist() == ["REVIEW", "ALLOW"]


@pytest.mark.parametrize("review, decline", [(-0.1, None), (1.1, None), (0.6, 0.5), (0.5, 1.5)])
def test_invalid_thresholds_are_refused(review, decline):
    with pytest.raises(ValueError):
        Thresholds(review=review, decline=decline)


def test_training_chose_the_thresholds_on_validation(trained):
    m = trained.metrics
    assert m["thresholds"]["chosen_on"] == "validation"
    validation = m["operating"]["validation"]
    assert validation["decline"]["precision"] >= m["thresholds"]["decline_min_precision"]
    assert validation["decline"]["count"] >= m["thresholds"]["decline_min_flagged"]
    assert validation["review"]["share_of_payments"] == pytest.approx(m["thresholds"]["review_share"], abs=0.005)
