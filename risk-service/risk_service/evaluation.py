"""Metrics for imbalanced fraud data: PR-AUC, precision and recall at the thresholds with confidence
intervals, decision matrices, and what precision would be at realistic fraud rates. No accuracy: a
model that never flags anything scores high accuracy on fraud data.
"""

from __future__ import annotations

import math

import numpy as np
from scipy.stats import beta
from sklearn.metrics import average_precision_score, roc_auc_score

from risk_service.thresholds import ALLOW, DECLINE, REVIEW, Thresholds

_Z95 = 1.959963984540054


def wilson(successes: int, trials: int) -> list[float] | None:
    """Wilson score 95% interval for a proportion, or None when there are no trials."""
    if trials == 0:
        return None
    p = successes / trials
    denominator = 1 + _Z95 ** 2 / trials
    centre = (p + _Z95 ** 2 / (2 * trials)) / denominator
    half = _Z95 * math.sqrt(p * (1 - p) / trials + _Z95 ** 2 / (4 * trials ** 2)) / denominator
    return [max(0.0, centre - half), min(1.0, centre + half)]


def upper_bound_95(events: int, trials: int) -> float:
    """One-sided 95% upper bound on a rate (exact, Clopper-Pearson). With 0 events it is about 3/trials:
    the "rule of three"."""
    if trials == 0:
        return 1.0
    if events >= trials:
        return 1.0
    return float(beta.ppf(0.95, events + 1, trials - events))


def ratio(numerator: int, denominator: int) -> float | None:
    return numerator / denominator if denominator else None


def rank_metrics(y_true, scores) -> dict:
    """Threshold-free metrics. PR-AUC is average precision (step-wise; the trapezoid rule overstates it),
    reported next to the fraud rate, which is what random scores would get."""
    y = np.asarray(y_true)
    s = np.asarray(scores, dtype=np.float64)
    return {
        "payments": int(y.size),
        "fraud": int(y.sum()),
        "fraud_rate": float(y.mean()),
        "pr_auc": float(average_precision_score(y, s)),
        "roc_auc": float(roc_auc_score(y, s)),
    }


def decision_matrix(y_true, bands) -> dict:
    """How many genuine and fraudulent payments land in each band."""
    y = np.asarray(y_true)
    bands = np.asarray(bands)
    return {band: {"genuine": int(((bands == band) & (y == 0)).sum()),
                   "fraud": int(((bands == band) & (y == 1)).sum())}
            for band in (DECLINE, REVIEW, ALLOW)}


def operating_report(y_true, scores, thresholds: Thresholds, days: float) -> dict:
    """What the thresholds do to a set of payments covering `days` days."""
    y = np.asarray(y_true)
    matrix = decision_matrix(y, thresholds.bands(scores))
    fraud = int(y.sum())
    genuine = int(y.size - fraud)
    declined_fraud, declined_genuine = matrix[DECLINE]["fraud"], matrix[DECLINE]["genuine"]
    reviewed_fraud, reviewed_genuine = matrix[REVIEW]["fraud"], matrix[REVIEW]["genuine"]
    declined = declined_fraud + declined_genuine
    reviewed = reviewed_fraud + reviewed_genuine
    caught = declined_fraud + reviewed_fraud
    return {
        "payments": int(y.size),
        "fraud": fraud,
        "genuine": genuine,
        "days": days,
        "matrix": matrix,
        "decline": {
            "count": declined,
            "precision": ratio(declined_fraud, declined),
            "precision_ci95": wilson(declined_fraud, declined),
            "recall": ratio(declined_fraud, fraud),
            "recall_ci95": wilson(declined_fraud, fraud),
            "genuine_declined": declined_genuine,
            "false_decline_rate": ratio(declined_genuine, genuine),
            "false_decline_rate_upper95": upper_bound_95(declined_genuine, genuine),
        },
        "review": {
            "count": reviewed,
            "share_of_payments": ratio(reviewed, int(y.size)),
            "per_day": reviewed / days if days else None,
            "fraud_share": ratio(reviewed_fraud, reviewed),
            "fraud_share_ci95": wilson(reviewed_fraud, reviewed),
            "recall": ratio(reviewed_fraud, fraud),
        },
        "review_or_decline": {
            "count": declined + reviewed,
            "share_of_payments": ratio(declined + reviewed, int(y.size)),
            "recall": ratio(caught, fraud),
            "recall_ci95": wilson(caught, fraud),
            "flagged_rate_among_genuine": ratio(declined_genuine + reviewed_genuine, genuine),
            "flagged_rate_among_genuine_upper95": upper_bound_95(declined_genuine + reviewed_genuine, genuine),
        },
        "fraud_allowed": matrix[ALLOW]["fraud"],
    }


def precision_at_fraud_rate(recall: float, false_positive_rate: float, fraud_rate: float) -> float | None:
    """Precision if fraud made up `fraud_rate` of payments, with the same recall and false-positive rate."""
    caught = recall * fraud_rate
    wrongly_flagged = false_positive_rate * (1 - fraud_rate)
    return caught / (caught + wrongly_flagged) if caught + wrongly_flagged > 0 else None


def realistic_precision(report: dict, fraud_rates=(0.01, 0.001)) -> list[dict]:
    """Decline precision on PaySim is measured where 1 in 10 payments is fraud. At realistic fraud rates
    the same false-decline rate costs far more precision, and a test set with few genuine payments can
    only bound that rate from above. Worst case uses the 95% upper bound of the false-decline rate."""
    decline = report["decline"]
    rows = []
    for fraud_rate in fraud_rates:
        rows.append({
            "fraud_rate": fraud_rate,
            "decline_precision_at_measured_rate": precision_at_fraud_rate(
                decline["recall"], decline["false_decline_rate"], fraud_rate),
            "decline_precision_worst_case": precision_at_fraud_rate(
                decline["recall"], decline["false_decline_rate_upper95"], fraud_rate),
        })
    return rows
