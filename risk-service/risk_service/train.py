"""Trains and evaluates the fraud model on PaySim; writes the model bundle and the reports.

    python -m risk_service.train [--data PATH] [--models-dir DIR] [--reports-dir DIR] [--seed N] [--no-plots]

Three models on the same time split: a one-line rule (flag when the amount equals the source balance),
logistic regression, and XGBoost, which is the one served. Thresholds are chosen on the validation days
and reported, unchanged, on the test days and on the late test.
"""

from __future__ import annotations

import argparse
import platform
import sys
import time
from pathlib import Path

import numpy as np
import pandas as pd
import scipy
import sklearn
import xgboost as xgb
from sklearn.linear_model import LogisticRegression
from sklearn.pipeline import make_pipeline
from sklearn.preprocessing import FunctionTransformer, StandardScaler

from risk_service import config, evaluation, paysim, report
from risk_service import thresholds as th
from risk_service.features import MODEL_FEATURES, check_no_leaks, features_from_frame
from risk_service.model import RiskModel, save_bundle, write_json
from risk_service.split import PARTS, TimeSplit

XGB_PARAMS = {
    "objective": "binary:logistic",
    # Early stopping watches validation log loss. Validation PR-AUC reaches 1.0 after two trees on this
    # data, so stopping on it kept a 2-tree model whose scores all sat between 0.45 and 0.55; log loss
    # keeps measuring how confident the model is until it starts to overfit.
    "eval_metric": "logloss",
    "tree_method": "hist",
    "max_depth": 4,
    "learning_rate": 0.05,
    "subsample": 0.8,
    "colsample_bytree": 0.8,
    "min_child_weight": 1.0,
    "reg_lambda": 1.0,
}
MAX_ROUNDS = 2000
EARLY_STOPPING_ROUNDS = 100

#: Seeds for the seed-stability table (the served model uses config.SEED).
STABILITY_SEEDS = (0, 1, 2, 3, 4)

#: Each variant drops one family of features that PaySim's simulator makes unrealistically strong.
ABLATIONS = {
    "without source-balance features": ("amount_paise", "to_balance_paise", "hour_of_day",
                                        "to_prior_incoming_count"),
    "without destination features": ("amount_paise", "from_balance_paise", "amount_to_from_balance",
                                     "hour_of_day"),
    "without hour of day": ("amount_paise", "from_balance_paise", "to_balance_paise",
                            "amount_to_from_balance", "to_prior_incoming_count"),
}

#: The trade-off tables: other DECLINE precision targets and REVIEW band sizes, chosen on validation.
PRECISION_TARGETS = (0.95, 0.98, 0.99, 0.995, 1.0)
REVIEW_SHARES = (0.005, 0.01, 0.02)
#: The ablation whose trade-offs are reported too: without the account-draining signal, the problem
#: stops being trivially separable, so it shows what choosing thresholds costs on harder data.
HARD_VARIANT = "without source-balance features"

#: Fixed example payments scored at training time. CI checks that the committed model still gives these
#: scores, so a library upgrade that silently changes predictions fails the build.
GOLDEN_PAYMENTS = (
    {"name": "empties the account into an empty, never-paid account at 03:00",
     "amount_paise": 25_000_000, "from_balance_paise": 25_000_000, "to_balance_paise": 0,
     "hour_of_day": 3, "to_prior_incoming_count": 0},
    {"name": "small payment to an established account at 14:00",
     "amount_paise": 250_000, "from_balance_paise": 5_000_000, "to_balance_paise": 1_200_000,
     "hour_of_day": 14, "to_prior_incoming_count": 12},
    {"name": "half the balance to an empty, never-paid account at 22:00",
     "amount_paise": 2_000_000, "from_balance_paise": 4_000_000, "to_balance_paise": 0,
     "hour_of_day": 22, "to_prior_incoming_count": 0},
    # What the model learned from PaySim, and where it would be wrong about honest customers:
    {"name": "the whole balance to an established account at 14:00, like moving savings",
     "amount_paise": 10_000_000, "from_balance_paise": 10_000_000, "to_balance_paise": 500_000,
     "hour_of_day": 14, "to_prior_incoming_count": 3},
    {"name": "99.9% of the balance to an empty, never-paid account at 14:00",
     "amount_paise": 9_990_000, "from_balance_paise": 10_000_000, "to_balance_paise": 0,
     "hour_of_day": 14, "to_prior_incoming_count": 0},
    {"name": "₹50 lakh of a ₹5 crore balance to an empty, never-paid account at 14:00",
     "amount_paise": 500_000_000, "from_balance_paise": 5_000_000_000, "to_balance_paise": 0,
     "hour_of_day": 14, "to_prior_incoming_count": 0},
)


def linear_design(matrix: np.ndarray) -> np.ndarray:
    """Logistic regression's encoding of the same facts: logs of amounts, balances and counts, flags for
    the cut-offs a linear model cannot find by itself, and one-hot hour."""
    amount, from_balance, to_balance, share, hour, prior = (matrix[:, i] for i in range(6))
    hours = np.zeros((len(matrix), 24))
    hours[np.arange(len(matrix)), hour.astype(int)] = 1.0
    return np.column_stack([
        np.log1p(amount), np.log1p(from_balance), np.log1p(to_balance), share,
        (share == 1.0).astype(float),   # the payment empties the source account
        (to_balance == 0).astype(float),  # the destination is empty
        np.log1p(prior), (prior == 0).astype(float),  # the destination has never been paid
        hours,
    ])


def fit_logistic(x_train: np.ndarray, y_train: np.ndarray, seed: int):
    model = make_pipeline(FunctionTransformer(linear_design), StandardScaler(),
                          LogisticRegression(class_weight="balanced", max_iter=5000, random_state=seed))
    return model.fit(x_train, y_train)


def fit_xgboost(x_train, y_train, x_val, y_val, seed: int,
                feature_names=MODEL_FEATURES) -> tuple[xgb.Booster, dict]:
    """XGBoost with genuine/fraud class weighting and early stopping on validation log loss. Returns the
    booster cut to its best number of trees."""
    check_no_leaks(feature_names)
    weight = float((y_train == 0).sum() / (y_train == 1).sum())
    params = {**XGB_PARAMS, "scale_pos_weight": weight, "seed": seed, "nthread": config.TRAIN_THREADS}
    train = xgb.DMatrix(x_train, label=y_train, feature_names=list(feature_names))
    validation = xgb.DMatrix(x_val, label=y_val, feature_names=list(feature_names))
    booster = xgb.train(params, train, num_boost_round=MAX_ROUNDS, evals=[(validation, "validation")],
                        early_stopping_rounds=EARLY_STOPPING_ROUNDS, verbose_eval=False)
    trees = booster.best_iteration + 1
    best = booster[:trees]
    best.feature_names = list(feature_names)
    return best, {"trees": trees, "scale_pos_weight": weight}


def _predict(booster: xgb.Booster, matrix: np.ndarray, feature_names) -> np.ndarray:
    return booster.predict(xgb.DMatrix(matrix, feature_names=list(feature_names))).astype(np.float64)


def library_versions() -> dict:
    return {"python": platform.python_version(), "numpy": np.__version__, "pandas": pd.__version__,
            "scikit-learn": sklearn.__version__, "scipy": scipy.__version__, "xgboost": xgb.__version__}


def run(data_path: Path, models_dir: Path, reports_dir: Path, seed: int = config.SEED,
        split: TimeSplit = TimeSplit(), make_plots: bool = True, ablations: bool = True,
        stability_seeds=STABILITY_SEEDS, log=print) -> dict:
    """The whole pipeline. Returns the metrics it writes to reports_dir/metrics.json."""
    clock = time.perf_counter()
    transfers, total_rows = paysim.read_transfers(data_path)
    payments = paysim.scored_payments(transfers)
    log(f"read {total_rows:,} rows: {len(transfers):,} transfers, {len(payments):,} that LedgerGuard would "
        f"score ({int(payments['is_fraud'].sum()):,} fraud)  [{time.perf_counter() - clock:.1f}s]")

    x = features_from_frame(payments)
    y = payments["is_fraud"].to_numpy(np.int64)
    steps = payments["step"].to_numpy(np.int64)
    masks = split.masks(steps)
    ranges = split.ranges(int(steps.max()))
    for part in PARTS:
        labels = y[masks[part]]
        if labels.sum() == 0 or (labels == 0).sum() == 0:
            raise ValueError(f"the {part} part needs both genuine and fraudulent payments")
    days = {part: (ranges[part][1] - ranges[part][0] + 1) / 24 for part in PARTS}
    train, val = masks["train"], masks["validation"]
    evaluated = ("validation", "test", "late_test")

    # 1. The rule baseline: no training, flags payments that empty the source account.
    rule = (payments["amount_paise"] == payments["from_balance_paise"]).to_numpy().astype(np.float64)

    # 2. Logistic regression.
    logistic = fit_logistic(x[train], y[train], seed)
    logistic_scores = logistic.predict_proba(x)[:, 1]

    # 3. XGBoost, thresholds on validation, then the bundle is saved and reloaded: every number below
    #    comes from the reloaded model, so it is the served model's.
    booster, fit = fit_xgboost(x[train], y[train], x[val], y[val], seed)
    chosen = th.choose(y[val], _predict(booster, x[val], MODEL_FEATURES))
    log(f"XGBoost: {fit['trees']} trees; thresholds review={chosen.review:.6f} decline={chosen.decline}  "
        f"[{time.perf_counter() - clock:.1f}s]")
    unsaved = RiskModel(booster, chosen, version="unsaved", metadata={})
    golden = [{**payment, **_scored(unsaved, payment)} for payment in GOLDEN_PAYMENTS]
    split_summary = {
        part: {"steps": list(ranges[part]), "days": [(ranges[part][0] - 1) // 24 + 1, (ranges[part][1] - 1) // 24 + 1],
               "payments": int(masks[part].sum()), "fraud": int(y[masks[part]].sum()),
               "fraud_rate": float(y[masks[part]].mean())}
        for part in PARTS}
    version = save_bundle(models_dir, booster, chosen, {
        "trained_on": {"dataset": data_path.name, "rows": total_rows, "transfers": len(transfers),
                       "scored_payments": len(payments), "split": split_summary},
        "threshold_rules": {"decline_min_precision": th.DECLINE_MIN_PRECISION,
                            "decline_min_flagged": th.DECLINE_MIN_FLAGGED,
                            "review_share": th.REVIEW_SHARE, "chosen_on": "validation"},
        "xgboost": {"params": XGB_PARAMS, "seed": seed, "trees": fit["trees"],
                    "scale_pos_weight": fit["scale_pos_weight"]},
        "library_versions": library_versions(),
        "golden_examples": golden,
    })
    model = RiskModel.load(models_dir)
    xgb_scores = model.scores(x)
    if not np.array_equal(xgb_scores[val], _predict(booster, x[val], MODEL_FEATURES)):
        raise AssertionError("the reloaded model scores differently from the trained one")
    for example in golden:
        if _scored(model, example)["score"] != example["score"]:
            raise AssertionError("the reloaded model scores a golden example differently")
    log(f"saved model {version} to {models_dir}")

    def by_part(scores):
        return {part: evaluation.rank_metrics(y[masks[part]], scores[masks[part]]) for part in evaluated}

    def operating(scores, thresholds):
        return {part: evaluation.operating_report(y[masks[part]], scores[masks[part]], thresholds, days[part])
                for part in evaluated}

    operating_xgb = operating(xgb_scores, chosen)
    logistic_thresholds = th.choose(y[val], logistic_scores[val])
    metrics = {
        "model_version": version,
        "seed": seed,
        "dataset": {"file": data_path.name, "sha256": paysim.sha256_of(data_path), "rows": total_rows,
                    "transfers": len(transfers), "scored_payments": len(payments),
                    "scored_fraud": int(y.sum())},
        "split": split_summary,
        "xgboost": {"params": XGB_PARAMS, "max_rounds": MAX_ROUNDS,
                    "early_stopping_rounds": EARLY_STOPPING_ROUNDS, **fit},
        "logistic_regression": {"class_weight": "balanced", "C": 1.0,
                                "encoding": "log1p amounts, balances and count; full-balance, empty-destination "
                                            "and never-paid flags; one-hot hour; standardised"},
        "models": {"rule": by_part(rule), "logistic_regression": by_part(logistic_scores),
                   "xgboost": by_part(xgb_scores)},
        "rule_operating": {part: _flag_report(y[masks[part]], rule[masks[part]]) for part in evaluated},
        "thresholds": {**chosen.to_json(), "decline_min_precision": th.DECLINE_MIN_PRECISION,
                       "decline_min_flagged": th.DECLINE_MIN_FLAGGED, "review_share": th.REVIEW_SHARE,
                       "chosen_on": "validation"},
        "operating": operating_xgb,
        "logistic_regression_operating": {"thresholds": logistic_thresholds.to_json(),
                                          **operating(logistic_scores, logistic_thresholds)},
        "realistic_precision": evaluation.realistic_precision(operating_xgb["test"]),
        "tradeoffs": {"served model": _tradeoff_tables(y, xgb_scores, masks, days)},
        "golden_examples": golden,
        "library_versions": library_versions(),
    }

    if ablations:
        rows = [_variant_row("all features (served model)", MODEL_FEATURES, fit["trees"], y, xgb_scores,
                             chosen, masks, days)]
        for name, columns in ABLATIONS.items():
            row, scores = _variant(name, columns, x, y, masks, days, seed)
            rows.append(row)
            if name == HARD_VARIANT:
                metrics["tradeoffs"][name] = _tradeoff_tables(y, scores, masks, days)
        metrics["ablations"] = rows
        log(f"ablations done  [{time.perf_counter() - clock:.1f}s]")
    if stability_seeds:
        runs = [_variant(f"seed {s}", MODEL_FEATURES, x, y, masks, days, s)[0] for s in stability_seeds]
        metrics["seed_stability"] = {"runs": runs, "summary": _summarise(runs)}
        log(f"seed stability done  [{time.perf_counter() - clock:.1f}s]")

    reports_dir.mkdir(parents=True, exist_ok=True)
    write_json(reports_dir / "metrics.json", metrics)
    with open(reports_dir / "results.md", "w", encoding="utf-8", newline="\n") as file:
        file.write(report.results_markdown(metrics))
    if make_plots:
        _plots(reports_dir, y, masks, rule, logistic_scores, xgb_scores, operating_xgb, chosen)
    log(f"wrote reports to {reports_dir}  [{time.perf_counter() - clock:.1f}s]")
    return metrics


def _scored(model: RiskModel, payment: dict) -> dict:
    inputs = {key: payment[key] for key in ("amount_paise", "from_balance_paise", "to_balance_paise",
                                            "hour_of_day", "to_prior_incoming_count")}
    result = model.score_payment(**inputs)
    return {"score": result.score, "band": result.band,
            "reason_codes": [reason.code for reason in result.reasons]}


def _flag_report(y: np.ndarray, flagged: np.ndarray) -> dict:
    hits = int(((flagged == 1) & (y == 1)).sum())
    count = int((flagged == 1).sum())
    return {"flagged": count, "precision": evaluation.ratio(hits, count),
            "precision_ci95": evaluation.wilson(hits, count), "recall": evaluation.ratio(hits, int(y.sum())),
            "recall_ci95": evaluation.wilson(hits, int(y.sum())), "genuine_flagged": count - hits}


def _tradeoff_tables(y, scores, masks, days) -> dict:
    """Other choices than the defaults, each made on validation and measured on the test days: DECLINE
    precision targets (without a review band), then REVIEW band sizes under the default DECLINE threshold."""
    val, test = masks["validation"], masks["test"]
    declines = []
    for target in PRECISION_TARGETS:
        decline = th.decline_threshold(y[val], scores[val], target, th.DECLINE_MIN_FLAGGED)
        flags = {part: (scores[masks[part]] >= decline).astype(int) if decline is not None
                 else np.zeros(int(masks[part].sum()), dtype=int) for part in ("validation", "test")}
        on_val = _flag_report(y[val], flags["validation"])
        on_test = _flag_report(y[test], flags["test"])
        declines.append({"decline_min_precision": target, "decline": decline,
                         "validation_precision": on_val["precision"], "validation_recall": on_val["recall"],
                         "test_declined": on_test["flagged"], "test_precision": on_test["precision"],
                         "test_recall": on_test["recall"], "test_genuine_declined": on_test["genuine_flagged"]})
    decline = th.decline_threshold(y[val], scores[val])
    reviews = []
    for share in REVIEW_SHARES:
        thresholds = th.Thresholds(review=th.review_threshold(scores[val], decline, share), decline=decline)
        on_val = evaluation.operating_report(y[val], scores[val], thresholds, days["validation"])
        on_test = evaluation.operating_report(y[test], scores[test], thresholds, days["test"])
        reviews.append({"review_share": share, "review": thresholds.review, "decline": decline,
                        "validation_review_share": on_val["review"]["share_of_payments"],
                        "test_review_count": on_test["review"]["count"],
                        "test_review_share": on_test["review"]["share_of_payments"],
                        "test_review_per_day": on_test["review"]["per_day"],
                        "test_review_fraud": on_test["matrix"]["REVIEW"]["fraud"],
                        "test_review_or_decline_recall": on_test["review_or_decline"]["recall"]})
    return {"decline": declines, "review": reviews}


def _variant(name, columns, x, y, masks, days, seed) -> tuple[dict, np.ndarray]:
    """Trains XGBoost on a subset of the features (or with another seed); reports it like the served model."""
    index = [MODEL_FEATURES.index(column) for column in columns]
    train, val = masks["train"], masks["validation"]
    booster, fit = fit_xgboost(x[train][:, index], y[train], x[val][:, index], y[val], seed, columns)
    scores = _predict(booster, x[:, index], columns)
    thresholds = th.choose(y[val], scores[val])
    return _variant_row(name, columns, fit["trees"], y, scores, thresholds, masks, days), scores


def _variant_row(name, columns, trees, y, scores, thresholds, masks, days) -> dict:
    test = masks["test"]
    ranked = evaluation.rank_metrics(y[test], scores[test])
    report_ = evaluation.operating_report(y[test], scores[test], thresholds, days["test"])
    late = evaluation.rank_metrics(y[masks["late_test"]], scores[masks["late_test"]])
    return {
        "name": name, "features": list(columns), "trees": trees, **thresholds.to_json(),
        "test_pr_auc": ranked["pr_auc"], "test_roc_auc": ranked["roc_auc"],
        "test_decline_precision": report_["decline"]["precision"],
        "test_decline_recall": report_["decline"]["recall"],
        "test_genuine_declined": report_["decline"]["genuine_declined"],
        "test_review_share": report_["review"]["share_of_payments"],
        "test_review_or_decline_recall": report_["review_or_decline"]["recall"],
        "late_test_pr_auc": late["pr_auc"],
    }


def _summarise(runs: list[dict]) -> dict:
    summary = {}
    for key in ("test_pr_auc", "test_roc_auc", "test_decline_precision", "test_decline_recall",
                "test_review_share", "test_review_or_decline_recall", "trees"):
        values = np.array([run[key] for run in runs if run[key] is not None], dtype=float)
        summary[key] = None if values.size == 0 else {  # None: no run declined anything, say
            "mean": float(values.mean()), "sd": float(values.std(ddof=1)) if values.size > 1 else 0.0,
            "min": float(values.min()), "max": float(values.max())}
    return summary


def _plots(reports_dir, y, masks, rule, logistic_scores, xgb_scores, operating_xgb, chosen) -> None:
    from risk_service import plots  # matplotlib only when charts are wanted

    test = masks["test"]
    t = operating_xgb["test"]
    rule_report = _flag_report(y[test], rule[test])
    decline = "off" if chosen.decline is None else f"{chosen.decline:.4f}"
    points = {}
    if t["decline"]["count"]:
        points["DECLINE"] = (f"DECLINE, score ≥ {decline}",
                             f"precision {t['decline']['precision']:.1%}, recall {t['decline']['recall']:.1%}",
                             t["decline"]["recall"], t["decline"]["precision"])
    flagged = t["review_or_decline"]["count"]
    if flagged:
        caught = t["matrix"]["DECLINE"]["fraud"] + t["matrix"]["REVIEW"]["fraud"]
        points["REVIEW"] = (f"REVIEW or DECLINE, score ≥ {chosen.review:.4f}",
                            f"precision {caught / flagged:.1%}, recall {t['review_or_decline']['recall']:.1%}",
                            t["review_or_decline"]["recall"], caught / flagged)
    plots.pr_curves(reports_dir / "pr_curve.png", y[test],
                    {"XGBoost": xgb_scores[test], "Logistic regression": logistic_scores[test]},
                    (rule_report["recall"], rule_report["precision"]), points,
                    f"Precision-recall on the test days (14-17), {int(test.sum()):,} payments")
    plots.decision_matrix(
        reports_dir / "confusion_matrix.png", t["matrix"],
        {"DECLINE": f"DECLINE\n≥ {decline}", "REVIEW": f"REVIEW\n{chosen.review:.4f}–{decline}",
         "ALLOW": f"ALLOW\n< {chosen.review:.4f}"},
        "XGBoost decisions on the test days (14-17)",
        "Thresholds chosen on the validation days; cell colour = share of the column's class")


def main(argv=None) -> None:
    parser = argparse.ArgumentParser(description="Train and evaluate the fraud model on PaySim.")
    parser.add_argument("--data", help=f"path of the PaySim CSV (default: ${config.DATASET_ENV})")
    parser.add_argument("--models-dir", type=Path, default=config.MODELS_DIR)
    parser.add_argument("--reports-dir", type=Path, default=config.REPORTS_DIR)
    parser.add_argument("--seed", type=int, default=config.SEED)
    parser.add_argument("--no-plots", action="store_true", help="skip the PNG charts")
    args = parser.parse_args(argv)
    sys.stdout.reconfigure(errors="replace")  # a Windows pipe is cp1252; never crash on "≥"
    metrics = run(config.dataset_path(args.data), args.models_dir, args.reports_dir, seed=args.seed,
                  make_plots=not args.no_plots)
    print()
    print(report.summary(metrics))


if __name__ == "__main__":
    main()
