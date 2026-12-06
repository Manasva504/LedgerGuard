"""The split is by time: every training hour comes before every validation hour, and so on."""

from __future__ import annotations

import numpy as np
import pytest

from risk_service.split import PARTS, TimeSplit


def test_parts_follow_the_days():
    parts = TimeSplit().part_of([1, 240, 241, 312, 313, 408, 409, 743])
    assert parts.tolist() == ["train", "train", "validation", "validation", "test", "test",
                              "late_test", "late_test"]


def test_every_step_is_in_exactly_one_part():
    masks = TimeSplit().masks(np.arange(1, 744))
    assert set(masks) == set(PARTS)
    assert (sum(mask.astype(int) for mask in masks.values()) == 1).all()


def test_each_part_is_entirely_later_than_the_one_before():
    steps = np.random.default_rng(0).permutation(np.arange(1, 744))  # row order must not matter
    masks = TimeSplit().masks(steps)
    for earlier, later in zip(PARTS, PARTS[1:]):
        assert steps[masks[earlier]].max() < steps[masks[later]].min()


def test_ranges():
    assert TimeSplit().ranges(743) == {"train": (1, 240), "validation": (241, 312), "test": (313, 408),
                                       "late_test": (409, 743)}


@pytest.mark.parametrize("kwargs", [{"train_end": 0}, {"train_end": 312}, {"validation_end": 408}])
def test_parts_out_of_order_are_refused(kwargs):
    with pytest.raises(ValueError):
        TimeSplit(**kwargs)


def test_steps_start_at_one():
    with pytest.raises(ValueError, match="start at 1"):
        TimeSplit().part_of([0, 1])


def test_training_reports_its_split(trained):
    split = trained.metrics["split"]
    assert [split[part]["steps"] for part in PARTS] == [[1, 240], [241, 312], [313, 408], [409, 480]]
    assert [split[part]["days"] for part in PARTS] == [[1, 10], [11, 13], [14, 17], [18, 20]]
    assert sum(split[part]["payments"] for part in PARTS) == trained.metrics["dataset"]["scored_payments"]
