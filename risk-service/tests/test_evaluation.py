"""The metrics: intervals, bounds and the decision matrix."""

from __future__ import annotations

import pytest

from risk_service.evaluation import operating_report, precision_at_fraud_rate, upper_bound_95, wilson
from risk_service.thresholds import Thresholds


def test_wilson_interval():
    low, high = wilson(0, 10)
    assert low == 0.0
    assert high == pytest.approx(0.2775, abs=1e-4)
    assert wilson(0, 0) is None


def test_zero_events_give_the_rule_of_three():
    assert upper_bound_95(0, 4_377) == pytest.approx(3 / 4_377, rel=0.01)
    assert upper_bound_95(5, 5) == 1.0


def test_precision_falls_with_the_fraud_rate():
    assert precision_at_fraud_rate(1.0, 0.0, 0.001) == 1.0
    assert precision_at_fraud_rate(1.0, 0.001, 0.01) == pytest.approx(0.01 / (0.01 + 0.001 * 0.99))
    assert precision_at_fraud_rate(0.0, 0.0, 0.01) is None


def test_operating_report_counts_each_band():
    y = [1, 1, 1, 0, 0, 0, 0, 1]
    scores = [0.99, 0.95, 0.5, 0.96, 0.5, 0.1, 0.0, 0.05]
    report = operating_report(y, scores, Thresholds(review=0.4, decline=0.9), days=2.0)
    assert report["matrix"] == {"DECLINE": {"genuine": 1, "fraud": 2}, "REVIEW": {"genuine": 1, "fraud": 1},
                                "ALLOW": {"genuine": 2, "fraud": 1}}
    assert report["decline"]["precision"] == pytest.approx(2 / 3)
    assert report["decline"]["recall"] == 0.5
    assert report["review"]["per_day"] == 1.0
    assert report["review_or_decline"]["recall"] == 0.75
    assert report["fraud_allowed"] == 1
