"""Regressions for the migration immutability CI guard."""

import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent))

from check_migration_immutability import MIGRATION_DIR

ROOT = Path(__file__).resolve().parents[2]
GUARD = ROOT / ".github/scripts/check_migration_immutability.py"
EXISTING = MIGRATION_DIR / "V80__existing.sql"


class MigrationImmutabilityTest(unittest.TestCase):
    def setUp(self):
        self.temp_dir = tempfile.TemporaryDirectory()
        self.repo = Path(self.temp_dir.name)
        self.git("init", "-b", "main")
        self.git("config", "user.email", "ci@example.invalid")
        self.git("config", "user.name", "CI")
        (self.repo / MIGRATION_DIR).mkdir(parents=True)
        (self.repo / EXISTING).write_text("select 1;\n", encoding="utf-8")
        self.git("add", ".")
        self.git("commit", "-m", "base")
        self.base = self.git("rev-parse", "HEAD").stdout.strip()
        self.git("checkout", "-b", "feature")

    def tearDown(self):
        self.temp_dir.cleanup()

    def git(self, *args: str) -> subprocess.CompletedProcess[str]:
        return subprocess.run(
            ["git", *args],
            cwd=self.repo,
            check=True,
            text=True,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
        )

    def commit(self) -> None:
        self.git("add", "-A")
        self.git("commit", "-m", "change")

    def guard(self, base: str | None = None) -> subprocess.CompletedProcess[str]:
        return subprocess.run(
            [
                sys.executable,
                str(GUARD),
                "--repo-root",
                str(self.repo),
                "--base",
                self.base if base is None else base,
                "--head",
                "HEAD",
            ],
            text=True,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            check=False,
        )

    def test_new_migration_is_allowed(self):
        (self.repo / MIGRATION_DIR / "V81__new.sql").write_text("select 2;\n", encoding="utf-8")
        self.commit()

        result = self.guard()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("allowed new migration", result.stdout)

    def test_dotted_and_underscored_versions_are_allowed(self):
        for name in ("V81.1__new.sql", "V81_1__new.sql", "V81.1.2__new.sql"):
            (self.repo / MIGRATION_DIR / name).write_text("select 2;\n", encoding="utf-8")
        self.commit()

        result = self.guard()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("3 new migration(s)", result.stdout)

    def test_invalid_version_name_is_rejected(self):
        (self.repo / MIGRATION_DIR / "V81draft__new.sql").write_text("select 2;\n", encoding="utf-8")
        self.commit()

        result = self.guard()

        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn("not a versioned", result.stderr)

    def test_unsafe_description_characters_are_rejected(self):
        for name in ("V81__new migration.sql", "V81__new!.sql"):
            (self.repo / MIGRATION_DIR / name).write_text("select 2;\n", encoding="utf-8")
        self.commit()

        result = self.guard()

        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn("not a versioned", result.stderr)

    def test_safe_description_punctuation_is_allowed(self):
        for name in ("V81__new-migration.sql", "V81__new.migration.sql"):
            (self.repo / MIGRATION_DIR / name).write_text("select 2;\n", encoding="utf-8")
        self.commit()

        result = self.guard()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("2 new migration(s)", result.stdout)

    def test_symlinked_migration_is_rejected(self):
        (self.repo / "outside.sql").write_text("select 3;\n", encoding="utf-8")
        (self.repo / MIGRATION_DIR / "V81__linked.sql").symlink_to(Path("../outside.sql"))
        self.commit()

        result = self.guard()

        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn("symlink", result.stderr)

    def test_modified_migration_is_rejected(self):
        (self.repo / EXISTING).write_text("select 1; -- edited\n", encoding="utf-8")
        self.commit()

        result = self.guard()

        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn("modified", result.stderr)

    def test_deleted_migration_is_rejected(self):
        (self.repo / EXISTING).unlink()
        self.commit()

        result = self.guard()

        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn("deleted", result.stderr)

    def test_renamed_migration_is_rejected(self):
        self.git("mv", str(EXISTING), str(MIGRATION_DIR / "V81__renamed.sql"))
        self.commit()

        result = self.guard()

        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertRegex(result.stderr, r"deleted|not allowed")

    def test_non_migration_addition_is_rejected(self):
        (self.repo / MIGRATION_DIR / "README.md").write_text("notes\n", encoding="utf-8")
        self.commit()

        result = self.guard()

        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn("not a versioned", result.stderr)

    def test_changes_outside_migration_directory_are_ignored(self):
        (self.repo / "README.md").write_text("notes\n", encoding="utf-8")
        self.commit()

        result = self.guard()

        self.assertEqual(result.returncode, 0, result.stderr)

    def test_initial_push_is_skipped(self):
        result = self.guard(base="0" * 40)

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("skipped", result.stdout)

    def test_missing_base_is_rejected(self):
        result = self.guard(base="")

        self.assertEqual(result.returncode, 2, result.stdout + result.stderr)
        self.assertIn("requires a base commit", result.stderr)


if __name__ == "__main__":
    unittest.main()
