"""Tests for the Oracle/PostgreSQL Flyway parity gate. No database is involved."""

from __future__ import annotations

import contextlib
import io
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import check_flyway_schema_parity as parity  # noqa: E402

ORACLE = parity.ORACLE_DIR
PG = parity.PG_DIR
BASE = {
    f"{ORACLE}/V1__init.sql": "create table a(x int);",
    f"{PG}/V1__init.sql": "create table a(x int);",
    f"{PG}/V2__legacy_only.sql": "select 1;",
    f"{ORACLE}/V3__idx.sql": "select 1;",
    f"{PG}/V3__idx.sql": "select 1;",
}


class ParityGateTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.baseline = self.root / "baseline.json"
        self.put(BASE)
        self.assertEqual(self.run_gate("--write-baseline"), 0)

    def put(self, files):
        for relative, body in files.items():
            path = self.root / relative
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(body, encoding="utf-8")

    def run_gate(self, *extra):
        sink = io.StringIO()
        with contextlib.redirect_stdout(sink), contextlib.redirect_stderr(sink):
            code = parity.main(
                ["--repo-root", str(self.root), "--baseline", str(self.baseline)]
                + list(extra)
            )
        self.output = sink.getvalue()
        return code

    def assert_fails(self, files, expected):
        self.put(files)
        self.assertEqual(self.run_gate(), 2, self.output)
        self.assertIn(expected, self.output)

    def assert_passes(self, files):
        self.put(files)
        self.assertEqual(self.run_gate(), 0, self.output)

    def test_unchanged_tree_passes(self):
        self.assert_passes({})

    def test_new_single_dialect_migration_fails(self):
        self.assert_fails({f"{PG}/V4__new_thing.sql": "select 1;"}, "new_thing")

    def test_pair_added_to_both_dialects_passes(self):
        self.assert_passes(
            {f"{PG}/V4__new.sql": "select 1;", f"{ORACLE}/V9__new.sql": "select 1;"}
        )

    def test_reusing_an_old_slug_on_one_side_fails(self):
        self.assert_fails({f"{PG}/V4__idx.sql": "select 1;"}, "idx")

    def test_removing_one_side_fails(self):
        (self.root / ORACLE / "V3__idx.sql").unlink()
        self.assert_fails({}, "idx")

    def test_resolved_drift_requires_a_refreshed_baseline(self):
        self.assert_fails(
            {f"{ORACLE}/V4__legacy_only.sql": "select 1;"}, "--write-baseline"
        )

    def test_editing_a_baselined_file_passes(self):
        self.assert_passes({f"{PG}/V2__legacy_only.sql": "-- note\nselect 1;"})

    def test_marker_covers_both_slug_and_table_checks(self):
        self.assert_passes(
            {
                f"{PG}/V4__pg_tbl.sql": "-- allow-single-dialect: pg extension\n"
                "create table c(x int);"
            }
        )

    def test_marker_without_a_reason_is_ignored(self):
        self.assert_fails(
            {f"{PG}/V4__pg_tbl.sql": "-- allow-single-dialect:\nselect 1;"}, "pg_tbl"
        )

    def test_table_missing_from_one_side_of_a_pair_fails(self):
        self.assert_fails(
            {
                f"{PG}/V4__same.sql": "create table d(x int);",
                f"{ORACLE}/V4__same.sql": "select 1;",
            },
            "'d'",
        )

    def test_statements_replay_in_file_order(self):
        recreate = "drop table if exists e; create table e(x int);"
        self.assert_fails(
            {
                f"{PG}/V4__same.sql": recreate,
                f"{ORACLE}/V4__same.sql": "select 1;",
            },
            "'e'",
        )

    def test_unrecognised_sql_file_name_fails(self):
        self.assert_fails({f"{PG}/V4_typo.sql": "select 1;"}, "V4_typo.sql")

    def test_equivalent_versions_are_duplicates(self):
        self.assert_fails(
            {f"{PG}/V3_0__x.sql": "select 1;", f"{ORACLE}/V4__x.sql": "select 1;"},
            "duplicate version",
        )

    def test_nested_migrations_are_checked(self):
        self.assert_fails({f"{PG}/sub/V4__nested.sql": "select 1;"}, "nested")

    def test_missing_baseline_is_an_error(self):
        self.baseline.unlink()
        self.assertEqual(self.run_gate(), 1, self.output)


if __name__ == "__main__":
    unittest.main()
