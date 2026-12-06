"""Splitting by time, never at random: PaySim's step is an hour, so earlier steps train and later steps test."""

from __future__ import annotations

from dataclasses import dataclass

import numpy as np

PARTS = ("train", "validation", "test", "late_test")


@dataclass(frozen=True)
class TimeSplit:
    """The last step (inclusive) of each part. The late test runs from test_end + 1 to the last step.

    Validation picks the number of trees and the thresholds. The test is days 14-17. After step 408
    PaySim's genuine traffic collapses while its fraud continues, so steps 409-743 are reported as a
    second, separate test (the late test) rather than mixed into the first.
    """

    train_end: int = 240        # days 1-10
    validation_end: int = 312   # days 11-13
    test_end: int = 408         # days 14-17

    def __post_init__(self) -> None:
        if not 0 < self.train_end < self.validation_end < self.test_end:
            raise ValueError("expected 0 < train_end < validation_end < test_end")

    def part_of(self, steps) -> np.ndarray:
        """The part ("train", "validation", "test" or "late_test") of each step."""
        steps = np.asarray(steps)
        if steps.size and steps.min() < 1:
            raise ValueError("PaySim steps start at 1")
        return np.select(
            [steps <= self.train_end, steps <= self.validation_end, steps <= self.test_end],
            ["train", "validation", "test"], default="late_test")

    def masks(self, steps) -> dict[str, np.ndarray]:
        """A boolean mask per part; together they cover every row exactly once."""
        parts = self.part_of(steps)
        return {part: parts == part for part in PARTS}

    def ranges(self, last_step: int) -> dict[str, tuple[int, int]]:
        """The first and last step of each part."""
        return {"train": (1, self.train_end),
                "validation": (self.train_end + 1, self.validation_end),
                "test": (self.validation_end + 1, self.test_end),
                "late_test": (self.test_end + 1, last_step)}
