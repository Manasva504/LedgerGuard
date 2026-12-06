"""The report charts, as static PNGs. Only training and the data analysis import this module.

Colours are the validated default palette of the dataviz guide: slot 1 blue for XGBoost and genuine
payments, slot 2 orange for logistic regression and fraud, grey for baselines. Orange sits below 3:1
contrast on white, so every chart also labels its marks directly and the reports repeat each number in
a table.
"""

from __future__ import annotations

from pathlib import Path

import matplotlib

matplotlib.use("Agg")  # files only, no window

import matplotlib.pyplot as plt  # noqa: E402
import numpy as np  # noqa: E402
from matplotlib import font_manager  # noqa: E402
from matplotlib.colors import LinearSegmentedColormap  # noqa: E402
from matplotlib.ticker import FuncFormatter  # noqa: E402
from sklearn.metrics import precision_recall_curve  # noqa: E402

BLUE, ORANGE = "#257de0", "#f47230"
INK, INK_2 = "#191919", "#666666"
GRID, AXIS, SHADE = "#e7e7e7", "#c2c2c2", "#f3f3f3"
SEQUENTIAL = ["#cce3fd", "#9dc8f7", "#6aabf1", "#338ced", "#2370cd", "#1757ac", "#0f4a96"]
THOUSANDS = FuncFormatter(lambda value, _: f"{value:,.0f}")

# The system sans where there is one (Windows), else matplotlib's own.
_SEGOE = any(font.name == "Segoe UI" for font in font_manager.fontManager.ttflist)

plt.rcParams.update({
    "font.family": "Segoe UI" if _SEGOE else "DejaVu Sans",
    "font.size": 10,
    "text.color": INK,
    "axes.edgecolor": AXIS,
    "axes.linewidth": 0.8,
    "axes.labelcolor": INK_2,
    "axes.titlesize": 12,
    "axes.titleweight": "semibold" if _SEGOE else "bold",
    "axes.titlelocation": "left",
    "axes.titlecolor": INK,
    "axes.spines.top": False,
    "axes.spines.right": False,
    "axes.grid": True,
    "grid.color": GRID,
    "grid.linewidth": 0.8,
    "xtick.color": INK_2,
    "ytick.color": INK_2,
    "legend.frameon": False,
    "legend.labelcolor": INK,
    "figure.facecolor": "white",
    "savefig.facecolor": "white",
})


def _save(fig, path: Path) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    # No "Software" stamp, so the same chart is byte-identical on a rerun.
    fig.savefig(path, dpi=150, bbox_inches="tight", metadata={"Software": None})
    plt.close(fig)


def pr_curves(path: Path, y_true, curves: dict[str, np.ndarray], rule_point: tuple[float, float],
              operating_points: dict[str, tuple[str, str, float, float]], title: str) -> None:
    """Precision-recall curves of the models on one data set, with the rule baseline as a point, the
    chosen thresholds marked on the XGBoost curve, and a zoomed panel of the top-right corner.
    `operating_points` maps "DECLINE" and "REVIEW" to (name, detail, recall, precision)."""
    y = np.asarray(y_true)
    fraud_rate = float(y.mean())
    colours = {"XGBoost": BLUE, "Logistic regression": ORANGE}
    markers = {"DECLINE": "s", "REVIEW": "D"}
    corner = min([rule_point[0], rule_point[1]] + [v for *_, r, p in operating_points.values() for v in (r, p)])
    zoom_from = max(0.0, np.floor((corner - 0.03) * 20) / 20)

    # Draw logistic regression first and wider, so that where the two curves coincide both stay visible.
    widths = {"Logistic regression": 4.0, "XGBoost": 1.6}
    order = sorted(curves, key=lambda name: name != "Logistic regression")

    fig, axes = plt.subplots(1, 2, figsize=(11, 4.8))
    for ax, lower in zip(axes, (0.0, zoom_from)):
        for name in order:
            precision, recall, _ = precision_recall_curve(y, curves[name])
            ax.step(recall, precision, where="post", color=colours[name], linewidth=widths[name], label=name,
                    alpha=0.55 if name == "Logistic regression" else 1.0,
                    solid_joinstyle="round", solid_capstyle="round")
        ax.axhline(fraud_rate, color=AXIS, linewidth=1)
        ax.plot(*rule_point, marker="o", markersize=8, color=INK_2, markeredgecolor="white",
                markeredgewidth=1.5, linestyle="none", label="Rule: amount = source balance", zorder=4)
        for band, (name, _, recall, precision) in operating_points.items():
            ax.plot(recall, precision, marker=markers[band], markersize=8, color=BLUE, markeredgecolor="white",
                    markeredgewidth=1.5, linestyle="none", label=name, zorder=5)
        ax.set_xlim(lower, 1.004)
        ax.set_ylim(lower, 1.006 if lower == 0 else 1.0 + (1.0 - lower) * 0.02)
        ax.set_xlabel("Recall (share of fraud caught)")
        ax.set_ylabel("Precision (share of flagged that is fraud)")

    # Direct labels in the zoom. The rule and the DECLINE point usually share precision 1.0, so the DECLINE
    # label hangs below the rule's on a leader line, and the REVIEW label sits left of its point.
    zoom = axes[1]
    zoom.annotate(f"Rule: amount = source balance\nprecision {rule_point[1]:.1%}, recall {rule_point[0]:.1%}",
                  rule_point, xytext=(0, -12), textcoords="offset points", ha="center", va="top",
                  fontsize=9, color=INK)
    placement = {"DECLINE": ((-14, -46), "top", (1, 1)), "REVIEW": ((-14, 0), "center", (1, 0.5))}
    for band, (name, detail, recall, precision) in operating_points.items():
        offset, va, corner_of_text = placement[band]
        zoom.annotate(f"{name}\n{detail}", (recall, precision), xytext=offset, textcoords="offset points",
                      ha="right", va=va, fontsize=9, color=INK,
                      arrowprops={"arrowstyle": "-", "color": INK_2, "linewidth": 0.8, "relpos": corner_of_text,
                                  "shrinkA": 1, "shrinkB": 5})
    axes[0].text(0.02, fraud_rate + 0.02, f"Random scores: precision = fraud rate, {fraud_rate:.1%}",
                 color=INK_2, fontsize=9)
    axes[0].set_title(title)
    axes[1].set_title(f"Zoom: recall and precision from {zoom_from:.2f}")
    axes[0].legend(loc="center left", bbox_to_anchor=(0.02, 0.5))
    fig.tight_layout()
    _save(fig, path)


def decision_matrix(path: Path, matrix: dict, row_labels: dict[str, str], title: str, subtitle: str) -> None:
    """ALLOW / REVIEW / DECLINE against genuine / fraud. Each cell shows its count and the share of its
    column's class; the fill encodes that share (one hue, light to dark)."""
    bands = ["DECLINE", "REVIEW", "ALLOW"]
    classes = ["genuine", "fraud"]
    counts = np.array([[matrix[b][c] for c in classes] for b in bands], dtype=float)
    totals = counts.sum(axis=0)
    shares = np.divide(counts, totals, out=np.zeros_like(counts), where=totals > 0)

    fig, ax = plt.subplots(figsize=(6.6, 4.4))
    fig.subplots_adjust(left=0.2, right=0.98, top=0.74, bottom=0.03)
    ax.imshow(shares, cmap=LinearSegmentedColormap.from_list("blue", SEQUENTIAL), vmin=0, vmax=1, aspect="auto")
    ax.grid(False)
    for spine in ax.spines.values():
        spine.set_visible(False)
    for i in range(len(bands)):
        for j in range(len(classes)):
            dark = shares[i, j] > 0.45
            ax.text(j, i, f"{int(counts[i, j]):,}\n{shares[i, j]:.1%} of {classes[j]}", ha="center",
                    va="center", fontsize=10, color="white" if dark else INK)
    # 2 px white gaps between cells
    for k in (0.5, 1.5):
        ax.axhline(k, color="white", linewidth=3)
    ax.axvline(0.5, color="white", linewidth=3)
    ax.set_xticks(range(2), [f"Genuine ({int(totals[0]):,})", f"Fraud ({int(totals[1]):,})"])
    ax.set_yticks(range(3), [row_labels[b] for b in bands])
    ax.tick_params(length=0)
    ax.xaxis.tick_top()
    fig.text(0.02, 0.96, title, fontsize=12, fontweight=plt.rcParams["axes.titleweight"], color=INK, va="top")
    fig.text(0.02, 0.895, subtitle, fontsize=9, color=INK_2, va="top")
    _save(fig, path)


def daily_volume(path: Path, days: np.ndarray, genuine: np.ndarray, fraud: np.ndarray,
                 parts: list[tuple[str, float, float]]) -> None:
    """Scored transfers per day (genuine and fraud, stacked) above the fraud share per day, with the
    time-split parts shaded."""
    days = np.asarray(days)
    genuine = np.asarray(genuine, dtype=float)
    fraud = np.asarray(fraud, dtype=float)
    share = np.divide(fraud, genuine + fraud, out=np.zeros_like(fraud), where=(genuine + fraud) > 0)

    fig, (top, bottom) = plt.subplots(2, 1, figsize=(11, 6.2), sharex=True,
                                      gridspec_kw={"height_ratios": [1.6, 1]})
    for ax in (top, bottom):
        for k, (name, start, end) in enumerate(parts):
            if k % 2 == 1:
                ax.axvspan(start - 0.5, end + 0.5, color=SHADE, zorder=0, linewidth=0)
        ax.set_axisbelow(True)
    top.bar(days, genuine, width=0.7, color=BLUE, label="Genuine", edgecolor="white", linewidth=1)
    top.bar(days, fraud, width=0.7, bottom=genuine, color=ORANGE, label="Fraud", edgecolor="white", linewidth=1)
    top.set_ylabel("Scored transfers per day")
    top.yaxis.set_major_formatter(THOUSANDS)
    top.legend(loc="lower right", bbox_to_anchor=(1.0, 1.0), ncols=2)
    top.set_title("Payments LedgerGuard would score (TRANSFER, 0 < amount ≤ source balance), per day")
    ymax = top.get_ylim()[1]
    for name, start, end in parts:
        top.text((start + end) / 2, ymax * 0.93, name, ha="center", va="top", fontsize=9, color=INK_2)

    bottom.plot(days, share * 100, color=ORANGE, linewidth=1.8, marker="o", markersize=4,
                markeredgecolor="white", markeredgewidth=1)
    bottom.set_ylabel("Fraud share (%)")
    bottom.set_ylim(0, 105)
    bottom.set_xlabel("Day (PaySim steps are hours; day 1 = steps 1-24)")
    bottom.set_xticks(days[::2] if len(days) > 16 else days)
    bottom.set_xlim(days.min() - 0.6, days.max() + 0.6)
    fig.tight_layout()
    _save(fig, path)
