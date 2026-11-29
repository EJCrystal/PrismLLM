#!/usr/bin/env python3
"""Reject edits, deletions, or renames of existing Flyway migrations.

CI compares the PR base (or the previous main commit on a push) with the
checked-out commit. Only new versioned V*.sql files in the migration
directory are allowed; every other change in that directory fails the job.
"""

from __future__ import annotations

import argparse
import re
import subprocess
import sys
from pathlib import Path

MIGRATION_DIR = Path("prism-db-migrations/src/main/resources/db/migration")
VERSIONED_MIGRATION = re.compile(r"^V[0-9]+(?:[._][0-9]+)*__[A-Za-z0-9_.-]+\.sql$")
ZERO_SHA = re.compile(r"^0+$")


def changed_migrations(repo_root: Path, base: str, head: str) -> list[tuple[str, str, str | None, str]]:
    """Return (status, path, old_path, dst_mode) entries under the migration directory.

    --raw keeps the destination file mode so symlinks (120000) and git links
    (160000) can be told apart from regular migration files.
    """
    completed = subprocess.run(
        [
            "git",
            "diff",
            "--raw",
            "-z",
            base,
            head,
            "--",
            str(MIGRATION_DIR),
        ],
        cwd=repo_root,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        check=False,
    )
    if completed.returncode != 0:
        detail = completed.stderr.decode("utf-8", "replace").strip()
        raise RuntimeError(detail or "git diff failed")

    fields = completed.stdout.decode("utf-8", "replace").split("\0")
    changes: list[tuple[str, str, str | None, str]] = []
    index = 0
    while index < len(fields):
        meta = fields[index]
        if not meta:
            index += 1
            continue
        parts = meta[1:].split(" ")
        if len(parts) != 5:
            raise RuntimeError("malformed git diff output")
        dst_mode, status = parts[1], parts[4]
        if status[0] in {"R", "C"}:
            if index + 2 >= len(fields):
                raise RuntimeError("malformed git diff output")
            changes.append((status, fields[index + 2], fields[index + 1], dst_mode))
            index += 3
        else:
            if index + 1 >= len(fields):
                raise RuntimeError("malformed git diff output")
            changes.append((status, fields[index + 1], None, dst_mode))
            index += 2
    return changes


def classify(changes: list[tuple[str, str, str | None, str]]) -> tuple[list[str], list[tuple[str, str]]]:
    """Split changes into allowed additions and forbidden migration changes."""
    allowed: list[str] = []
    violations: list[tuple[str, str]] = []
    for status, path, old_path, dst_mode in changes:
        code = status[0]
        if code == "A" and VERSIONED_MIGRATION.fullmatch(Path(path).name):
            if dst_mode == "120000":
                violations.append((path, "added migration is a symlink, not a regular file"))
            elif dst_mode == "160000":
                violations.append((path, "added migration is a git link (submodule), not a regular file"))
            else:
                allowed.append(path)
        elif code == "A":
            violations.append((path, "added file is not a versioned V*.sql migration"))
        elif code == "M":
            violations.append((path, "existing migration was modified"))
        elif code == "D":
            violations.append((path, "existing migration was deleted"))
        else:
            violations.append((path, f"change status {status} is not allowed"))
    return allowed, violations


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base", required=True, help="base commit SHA/ref")
    parser.add_argument("--head", default="HEAD", help="head commit SHA/ref")
    parser.add_argument("--repo-root", default=".", help="git work tree root")
    args = parser.parse_args(argv)

    if not args.base:
        print("::error::migration guard requires a base commit", file=sys.stderr)
        return 2
    if ZERO_SHA.fullmatch(args.base):
        print("No previous commit to compare; migration guard skipped for initial push.")
        return 0

    repo_root = Path(args.repo_root).resolve()
    try:
        changes = changed_migrations(repo_root, args.base, args.head)
    except RuntimeError as error:
        print(f"::error::migration guard could not inspect changes: {error}", file=sys.stderr)
        return 2

    allowed, violations = classify(changes)
    for path in allowed:
        print(f"allowed new migration: {path}")
    for path, reason in violations:
        print(f"::error file={path}::migration immutability: {reason}; only new V*.sql files are allowed")
        print(f"migration immutability violation: {path}: {reason}", file=sys.stderr)
    if violations:
        print(f"FAILED: {len(violations)} migration immutability violation(s)", file=sys.stderr)
        return 1
    print(f"OK: no existing migration changed ({len(allowed)} new migration(s))")
    return 0


if __name__ == "__main__":
    sys.exit(main())
