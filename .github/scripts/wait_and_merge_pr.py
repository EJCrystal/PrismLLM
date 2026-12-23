#!/usr/bin/env python3
"""Wait for required PR checks/statuses and squash-merge the pull request."""

from __future__ import annotations

import argparse
import json
import subprocess
import sys
import time
from dataclasses import dataclass
from typing import Callable


class MergeError(RuntimeError):
    """Raised when auto-merge cannot proceed safely."""


@dataclass(frozen=True)
class CheckRun:
    name: str
    status: str
    conclusion: str


def run_gh(args: list[str]) -> str:
    result = subprocess.run(["gh", *args], text=True, capture_output=True)
    if result.returncode != 0:
        raise MergeError(f"gh {' '.join(args)} failed: {result.stderr.strip()}")
    return result.stdout


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", required=True, help="Repository in owner/name form")
    parser.add_argument("--pr", required=True, type=int, help="Pull request number")
    parser.add_argument("--head-sha", required=True, help="Expected PR head commit SHA")
    parser.add_argument("--required-check", action="append", default=[], help="Required check run name; repeatable")
    parser.add_argument("--required-status", action="append", default=[], help="Required commit status context; repeatable")
    parser.add_argument("--timeout", type=int, default=2400, help="Maximum wait in seconds")
    parser.add_argument("--interval", type=int, default=30, help="Poll interval in seconds")
    args = parser.parse_args(argv)
    if args.timeout <= 0 or args.interval <= 0:
        parser.error("--timeout and --interval must be positive")
    return args


def fetch_check_runs(repo: str, sha: str, gh: Callable[[list[str]], str]) -> list[CheckRun]:
    raw = gh([
        "api",
        f"repos/{repo}/commits/{sha}/check-runs?per_page=100",
        "--paginate",
        "--jq",
        '.check_runs[] | [.name, .status, (.conclusion // "")] | @tsv',
    ])
    runs = []
    for line in raw.splitlines():
        if not line.strip():
            continue
        parts = line.split("\t")
        if len(parts) != 3:
            raise MergeError(f"Unexpected check-run row: {line!r}")
        runs.append(CheckRun(parts[0], parts[1], parts[2]))
    return runs


def fetch_statuses(repo: str, sha: str, gh: Callable[[list[str]], str]) -> dict[str, str]:
    raw = gh([
        "api",
        f"repos/{repo}/commits/{sha}/status?per_page=100",
        "--paginate",
        "--jq",
        '.statuses[] | [.context, .state] | @tsv',
    ])
    statuses: dict[str, str] = {}
    for line in raw.splitlines():
        if not line.strip():
            continue
        parts = line.split("\t")
        if len(parts) != 2:
            raise MergeError(f"Unexpected commit-status row: {line!r}")
        statuses.setdefault(parts[0], parts[1])
    return statuses


def evaluate_required(
    check_runs: list[CheckRun],
    statuses: dict[str, str],
    required_checks: list[str],
    required_statuses: list[str],
) -> tuple[list[str], list[str]]:
    by_name: dict[str, list[CheckRun]] = {}
    for check in check_runs:
        by_name.setdefault(check.name, []).append(check)

    failures: list[str] = []
    pending: list[str] = []
    for name in required_checks:
        runs = by_name.get(name, [])
        if not runs:
            pending.append(f"{name} (missing)")
            continue
        active = [run for run in runs if run.status != "completed"]
        if active:
            pending.append(f"{name} ({active[-1].status})")
            continue
        failed = [run for run in runs if run.conclusion != "success"]
        if failed:
            failures.append(f"{name} ({failed[-1].conclusion or 'unknown'})")

    for context in required_statuses:
        state = statuses.get(context)
        if state is None:
            pending.append(f"{context} (missing)")
        elif state == "success":
            continue
        elif state in {"failure", "error"}:
            failures.append(f"{context} ({state})")
        else:
            pending.append(f"{context} ({state})")
    return failures, pending


def wait_and_merge(
    *,
    repo: str,
    pr: int,
    head_sha: str,
    required_checks: list[str],
    required_statuses: list[str],
    timeout: int,
    interval: int,
    gh: Callable[[list[str]], str] = run_gh,
    sleep: Callable[[float], None] = time.sleep,
    monotonic: Callable[[], float] = time.monotonic,
) -> None:
    deadline = monotonic() + timeout
    last_progress = None
    while True:
        pr_info = json.loads(gh([
            "pr", "view", str(pr), "--repo", repo,
            "--json", "state,isDraft,mergeable,headRefOid",
        ]))
        state = pr_info.get("state")
        if state == "MERGED":
            print(f"PR #{pr} is already merged.")
            return
        if state != "OPEN":
            raise MergeError(f"PR #{pr} state is {state}; refusing to merge.")
        if pr_info.get("isDraft"):
            raise MergeError(f"PR #{pr} is a draft; refusing to merge.")
        actual_head = pr_info.get("headRefOid")
        if actual_head != head_sha:
            raise MergeError(f"PR #{pr} head moved from {head_sha} to {actual_head}; refusing to merge.")
        mergeable = pr_info.get("mergeable")
        if mergeable == "CONFLICTING":
            raise MergeError(f"PR #{pr} has merge conflicts.")

        check_runs = fetch_check_runs(repo, head_sha, gh)
        statuses = fetch_statuses(repo, head_sha, gh)
        failures, pending = evaluate_required(check_runs, statuses, required_checks, required_statuses)
        if failures:
            raise MergeError(f"PR #{pr} required checks failed: " + ", ".join(failures))

        progress = (
            f"PR #{pr} head={head_sha[:12]} mergeable={mergeable} "
            f"pending=[{', '.join(pending)}]"
        )
        if progress != last_progress:
            print(progress, flush=True)
            last_progress = progress

        now = monotonic()
        if not pending and mergeable == "MERGEABLE":
            if now > deadline:
                raise MergeError(f"Timed out after {timeout}s before merging PR #{pr}.")
            gh([
                "pr", "merge", str(pr), "--repo", repo,
                "--squash", "--delete-branch", "--match-head-commit", head_sha,
            ])
            merged = json.loads(gh(["pr", "view", str(pr), "--repo", repo, "--json", "state"]))
            if merged.get("state") != "MERGED":
                raise MergeError(f"PR #{pr} did not reach MERGED state (got {merged.get('state')}).")
            print(f"Merged PR #{pr} with squash merge.", flush=True)
            return

        if now >= deadline:
            reason = ", ".join(pending) or f"mergeable={mergeable}"
            raise MergeError(f"Timed out after {timeout}s waiting for PR #{pr}: {reason}")
        sleep(min(interval, deadline - now))


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv)
    try:
        wait_and_merge(
            repo=args.repo,
            pr=args.pr,
            head_sha=args.head_sha,
            required_checks=args.required_check,
            required_statuses=args.required_status,
            timeout=args.timeout,
            interval=args.interval,
        )
    except MergeError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
