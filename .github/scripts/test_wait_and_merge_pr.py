#!/usr/bin/env python3
"""Tests for wait_and_merge_pr.py."""

from __future__ import annotations

import json
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent))

from wait_and_merge_pr import CheckRun, MergeError, evaluate_required, wait_and_merge

HEAD = "a" * 40


def open_pr(head=HEAD, mergeable="MERGEABLE", draft=False):
    return {"state": "OPEN", "isDraft": draft, "mergeable": mergeable, "headRefOid": head}


def check_runs_tsv(*rows):
    return "\n".join("\t".join(row) for row in rows) + "\n"


def statuses_tsv(*rows):
    return "\n".join("\t".join(row) for row in rows) + "\n"


class FakeGh:
    def __init__(self, *, pr_states, check_runs, statuses, merge_error=None):
        self.pr_states = list(pr_states)
        self.check_runs = list(check_runs)
        self.statuses = list(statuses)
        self.merge_error = merge_error
        self.calls = []
        self.merged = False

    def __call__(self, args):
        self.calls.append(args)
        if args[:2] == ["pr", "view"]:
            if self.merged:
                return json.dumps({"state": "MERGED"})
            value = self.pr_states.pop(0) if len(self.pr_states) > 1 else self.pr_states[0]
            return json.dumps(value)
        if args[0] == "api" and "/check-runs" in args[1]:
            value = self.check_runs.pop(0) if len(self.check_runs) > 1 else self.check_runs[0]
            return value
        if args[0] == "api" and "/status?" in args[1]:
            value = self.statuses.pop(0) if len(self.statuses) > 1 else self.statuses[0]
            return value
        if args[:2] == ["pr", "merge"]:
            if self.merge_error is not None:
                raise MergeError(self.merge_error)
            self.merged = True
            return ""
        raise AssertionError(f"unexpected gh call: {args}")


def merge_calls(fake):
    return [call for call in fake.calls if call[:2] == ["pr", "merge"]]


def run_wait(fake, *, timeout=60, interval=1, monotonic=None, sleep=None):
    monotonic = monotonic or (lambda: 0.0)
    sleep = sleep or (lambda _: None)
    wait_and_merge(
        repo="EJCrystal/PrismLLM",
        pr=999,
        head_sha=HEAD,
        required_checks=["Test backend", "Check migration immutability"],
        required_statuses=["AI Review Gate"],
        timeout=timeout,
        interval=interval,
        gh=fake,
        sleep=sleep,
        monotonic=monotonic,
    )


def expect_merge_error(callable_):
    try:
        callable_()
    except MergeError as exc:
        return str(exc)
    raise AssertionError("expected MergeError")


def test_waits_for_required_check_and_ai_review_then_merges():
    fake = FakeGh(
        pr_states=[open_pr()],
        check_runs=[
            check_runs_tsv(
                ("Test backend", "in_progress", ""),
                ("Check migration immutability", "completed", "success"),
            ),
            check_runs_tsv(
                ("Test backend", "completed", "success"),
                ("Check migration immutability", "completed", "success"),
            ),
        ],
        statuses=[
            statuses_tsv(("AI Review Gate", "pending")),
            statuses_tsv(("AI Review Gate", "success")),
        ],
    )
    sleeps = []
    ticks = {"value": 0}

    def monotonic():
        ticks["value"] += 1
        return float(ticks["value"])

    run_wait(fake, monotonic=monotonic, sleep=sleeps.append)

    assert sleeps == [1]
    calls = merge_calls(fake)
    assert len(calls) == 1
    assert "--squash" in calls[0]
    assert "--delete-branch" in calls[0]
    assert "--match-head-commit" in calls[0]
    assert HEAD in calls[0]
    assert fake.merged

    status_calls = [call for call in fake.calls if call[0] == "api" and "/status?" in call[1]]
    assert status_calls
    assert "per_page=100" in status_calls[0][1]
    assert "--paginate" in status_calls[0]


def test_fails_when_required_check_fails():
    fake = FakeGh(
        pr_states=[open_pr()],
        check_runs=[check_runs_tsv(
            ("Test backend", "completed", "failure"),
            ("Check migration immutability", "completed", "success"),
        )],
        statuses=[statuses_tsv(("AI Review Gate", "success"))],
    )

    message = expect_merge_error(lambda: run_wait(fake))

    assert "Test backend" in message
    assert not merge_calls(fake)


def test_fails_when_ai_review_gate_fails():
    fake = FakeGh(
        pr_states=[open_pr()],
        check_runs=[check_runs_tsv(
            ("Test backend", "completed", "success"),
            ("Check migration immutability", "completed", "success"),
        )],
        statuses=[statuses_tsv(("AI Review Gate", "failure"))],
    )

    message = expect_merge_error(lambda: run_wait(fake))

    assert "AI Review Gate" in message
    assert not merge_calls(fake)


def test_fails_when_pr_head_moved():
    fake = FakeGh(
        pr_states=[open_pr(head="b" * 40)],
        check_runs=check_runs_tsv(("Test backend", "completed", "success")),
        statuses=statuses_tsv(("AI Review Gate", "success")),
    )

    message = expect_merge_error(lambda: run_wait(fake))

    assert "head moved" in message
    assert not merge_calls(fake)


def test_fails_when_pr_conflicts():
    fake = FakeGh(
        pr_states=[open_pr(mergeable="CONFLICTING")],
        check_runs=check_runs_tsv(("Test backend", "completed", "success")),
        statuses=statuses_tsv(("AI Review Gate", "success")),
    )

    message = expect_merge_error(lambda: run_wait(fake))

    assert "merge conflicts" in message
    assert not merge_calls(fake)


def test_already_merged_pr_exits_without_merge():
    fake = FakeGh(
        pr_states=[{"state": "MERGED"}],
        check_runs=[],
        statuses=[],
    )

    run_wait(fake)

    assert not merge_calls(fake)


def test_times_out_when_checks_stay_pending():
    fake = FakeGh(
        pr_states=[open_pr()],
        check_runs=[check_runs_tsv(
            ("Test backend", "in_progress", ""),
            ("Check migration immutability", "in_progress", ""),
        )],
        statuses=[statuses_tsv(("AI Review Gate", "pending"))],
    )
    sleeps = []
    ticks = {"value": 0}

    def monotonic():
        ticks["value"] += 10
        return float(ticks["value"])

    message = expect_merge_error(lambda: run_wait(fake, timeout=15, monotonic=monotonic, sleep=sleeps.append))

    assert "Timed out" in message
    assert "Test backend" in message
    assert "AI Review Gate" in message
    assert len(sleeps) == 1
    assert not merge_calls(fake)


def test_sleep_is_bounded_by_remaining_time_and_allows_merge_within_deadline():
    fake = FakeGh(
        pr_states=[open_pr()],
        check_runs=[
            check_runs_tsv(
                ("Test backend", "in_progress", ""),
                ("Check migration immutability", "completed", "success"),
            ),
            check_runs_tsv(
                ("Test backend", "completed", "success"),
                ("Check migration immutability", "completed", "success"),
            ),
        ],
        statuses=[
            statuses_tsv(("AI Review Gate", "pending")),
            statuses_tsv(("AI Review Gate", "success")),
        ],
    )
    sleeps = []
    ticks = iter([0, 10, 15])

    run_wait(fake, timeout=15, interval=30, monotonic=lambda: float(next(ticks)), sleep=sleeps.append)

    assert sleeps == [5.0]
    assert len(merge_calls(fake)) == 1


def test_does_not_merge_after_deadline_even_if_checks_become_ready():
    fake = FakeGh(
        pr_states=[open_pr()],
        check_runs=[
            check_runs_tsv(
                ("Test backend", "in_progress", ""),
                ("Check migration immutability", "completed", "success"),
            ),
            check_runs_tsv(
                ("Test backend", "completed", "success"),
                ("Check migration immutability", "completed", "success"),
            ),
        ],
        statuses=[
            statuses_tsv(("AI Review Gate", "pending")),
            statuses_tsv(("AI Review Gate", "success")),
        ],
    )
    sleeps = []
    ticks = iter([0, 10, 16])

    message = expect_merge_error(
        lambda: run_wait(fake, timeout=15, interval=30, monotonic=lambda: float(next(ticks)), sleep=sleeps.append)
    )

    assert "Timed out" in message
    assert sleeps == [5.0]
    assert not merge_calls(fake)


def test_merge_failure_is_reported():
    fake = FakeGh(
        pr_states=[open_pr()],
        check_runs=[check_runs_tsv(
            ("Test backend", "completed", "success"),
            ("Check migration immutability", "completed", "success"),
        )],
        statuses=[statuses_tsv(("AI Review Gate", "success"))],
        merge_error="branch protection denied merge",
    )

    message = expect_merge_error(lambda: run_wait(fake))

    assert "branch protection denied merge" in message


def test_duplicate_required_check_runs_must_all_succeed():
    runs = [
        CheckRun("Check migration immutability", "completed", "success"),
        CheckRun("Check migration immutability", "completed", "success"),
    ]
    assert evaluate_required(runs, {}, ["Check migration immutability"], []) == ([], [])

    runs_with_failure = [
        *runs,
        CheckRun("Check migration immutability", "completed", "failure"),
    ]
    failures, pending = evaluate_required(runs_with_failure, {}, ["Check migration immutability"], [])
    assert failures
    assert not pending


def test_missing_required_checks_and_statuses_are_pending():
    failures, pending = evaluate_required([], {}, ["Test backend"], ["AI Review Gate"])
    assert not failures
    assert pending == ["Test backend (missing)", "AI Review Gate (missing)"]


def test_skipped_required_check_is_not_accepted():
    failures, pending = evaluate_required(
        [CheckRun("Test backend", "completed", "skipped")],
        {},
        ["Test backend"],
        [],
    )
    assert failures == ["Test backend (skipped)"]
    assert not pending


def run_all() -> int:
    tests = [fn for name, fn in sorted(globals().items()) if name.startswith("test_")]
    failed = 0
    for fn in tests:
        try:
            fn()
            print(f"PASS {fn.__name__}")
        except AssertionError as exc:
            failed += 1
            print(f"FAIL {fn.__name__}: {exc}")
    print(f"{len(tests) - failed}/{len(tests)} passed")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(run_all())
