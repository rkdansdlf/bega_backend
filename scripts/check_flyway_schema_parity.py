#!/usr/bin/env python3
"""Static parity gate for the Oracle and PostgreSQL Flyway sets. No database needed.

Fails on:
  * an .sql file Flyway would not recognise, or a duplicated version
  * a change in per-slug file counts between the two sets (V<ver>__<slug>.sql)
  * a change in which tables are created by only one set

Differences that already exist are recorded in the baseline. The baseline must
match exactly, so both new and resolved differences require updating it:

    python3 scripts/check_flyway_schema_parity.py --write-baseline

A migration that is meant for one dialect only declares why, in the file:

    -- allow-single-dialect: <reason>

Slugs and table names are compared, not the SQL itself.
"""

from __future__ import annotations

import argparse
import json
import re
import sys
from collections import Counter
from pathlib import Path
from typing import Dict, List, Optional, Sequence, Tuple

ORACLE_DIR = "BEGA_PROJECT/src/main/resources/db/migration"
PG_DIR = "BEGA_PROJECT/src/main/resources/db/migration_postgresql"
DEFAULT_BASELINE = "scripts/flyway_parity_baseline.json"

VERSIONED_RE = re.compile(r"^V(\d+(?:[._]\d+)*)__(.+)\.sql$")
REPEATABLE_RE = re.compile(r"^R__(.+)\.sql$")
MARKER_RE = re.compile(r"--[ \t]*allow-single-dialect[ \t]*:[ \t]*\S", re.IGNORECASE)
COMMENT_RE = re.compile(r"/\*.*?\*/|--[^\n]*", re.DOTALL)
TABLE_RE = re.compile(
    r"\b(CREATE|DROP)\s+(?:GLOBAL\s+TEMPORARY\s+|UNLOGGED\s+)?TABLE\s+"
    r"(?:IF\s+(?:NOT\s+)?EXISTS\s+)?"
    r"(?:\"?\w+\"?\.)?\"?([A-Za-z_][\w$]*)",
    re.IGNORECASE,
)


def _version(text: str) -> Tuple[int, ...]:
    parts = [int(part) for part in re.split(r"[._]", text)]
    while len(parts) > 1 and parts[-1] == 0:  # Flyway treats 3 and 3.0 as equal.
        parts.pop()
    return tuple(parts)


def scan(directory: Path) -> Tuple[Counter, Dict[str, Tuple[bool, bool]], List[str]]:
    """Return slug counts, table -> (exists, single-dialect) and hard errors."""
    if not directory.is_dir():
        raise FileNotFoundError(f"migration directory not found: {directory}")
    errors: List[str] = []
    migrations = []
    versions: Dict[Tuple[int, ...], str] = {}
    for path in sorted(directory.rglob("*")):
        if not path.is_file() or path.suffix.lower() != ".sql":
            continue
        versioned = VERSIONED_RE.match(path.name)
        repeatable = REPEATABLE_RE.match(path.name)
        if versioned:
            version = _version(versioned.group(1))
            if version in versions:
                errors.append(
                    f"{directory.name}: duplicate version in "
                    f"{versions[version]} and {path.name}"
                )
            versions[version] = path.name
            migrations.append(((0, version), versioned.group(2).lower(), path))
        elif repeatable:
            slug = f"R:{repeatable.group(1).lower()}"
            migrations.append(((1, ()), slug, path))
        else:
            errors.append(
                f"{directory.name}: {path.name} is not a Flyway migration name"
            )

    slugs: Counter = Counter()
    tables: Dict[str, Tuple[bool, bool]] = {}
    for _, slug, path in sorted(migrations):
        text = path.read_text(encoding="utf-8", errors="replace")
        single = bool(MARKER_RE.search(text))
        if not single:
            slugs[slug] += 1
        for verb, table in TABLE_RE.findall(COMMENT_RE.sub(" ", text)):
            tables[table.lower()] = (verb.upper() == "CREATE", single)
    return slugs, tables, errors


def current_drift(repo_root: Path) -> Tuple[Dict, List[str]]:
    oracle_slugs, oracle_tables, oracle_errors = scan(repo_root / ORACLE_DIR)
    pg_slugs, pg_tables, pg_errors = scan(repo_root / PG_DIR)
    slug_drift = {
        slug: oracle_slugs[slug] - pg_slugs[slug]
        for slug in sorted(set(oracle_slugs) | set(pg_slugs))
        if oracle_slugs[slug] != pg_slugs[slug]
    }
    exempt = {
        name
        for tables in (oracle_tables, pg_tables)
        for name, (_, single) in tables.items()
        if single
    }
    oracle_live = {name for name, (exists, _) in oracle_tables.items() if exists}
    pg_live = {name for name, (exists, _) in pg_tables.items() if exists}
    drift = {
        "slug_drift": slug_drift,
        "oracle_only_tables": sorted(oracle_live - pg_live - exempt),
        "pg_only_tables": sorted(pg_live - oracle_live - exempt),
    }
    return drift, oracle_errors + pg_errors


def compare(current: Dict, baseline: Dict) -> List[str]:
    failures: List[str] = []
    now, before = current["slug_drift"], baseline["slug_drift"]
    for slug in sorted(set(now) | set(before)):
        if now.get(slug, 0) != before.get(slug, 0):
            failures.append(
                f"slug '{slug}': Oracle minus PostgreSQL file count is "
                f"{now.get(slug, 0)}, baseline has {before.get(slug, 0)}"
            )
    for key in ("oracle_only_tables", "pg_only_tables"):
        added = sorted(set(current[key]) - set(baseline[key]))
        removed = sorted(set(baseline[key]) - set(current[key]))
        if added:
            failures.append(f"{key}: new {added}")
        if removed:
            failures.append(f"{key}: no longer present {removed}")
    return failures


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="Oracle/PostgreSQL Flyway parity gate")
    parser.add_argument("--repo-root", default=".", help="bega_backend root")
    parser.add_argument("--baseline", help=f"default: <root>/{DEFAULT_BASELINE}")
    parser.add_argument("--write-baseline", action="store_true")
    args = parser.parse_args(argv)
    repo_root = Path(args.repo_root)
    baseline_path = Path(args.baseline or repo_root / DEFAULT_BASELINE)

    try:
        drift, errors = current_drift(repo_root)
        if args.write_baseline and not errors:
            baseline_path.write_text(
                json.dumps(drift, ensure_ascii=False, indent=2) + "\n",
                encoding="utf-8",
            )
            print(f"Baseline written to {baseline_path}")
            return 0
        failures = list(errors)
        if not args.write_baseline:
            baseline = json.loads(baseline_path.read_text(encoding="utf-8"))
            changes = compare(drift, baseline)
            if changes:
                failures += changes
                failures.append(
                    "Add the missing dialect, or mark an intentional one with "
                    "'-- allow-single-dialect: <reason>'. After resolving old "
                    "differences, rerun with --write-baseline."
                )
    except (OSError, ValueError, KeyError) as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1

    if failures:
        print("[FAIL] Flyway parity", file=sys.stderr)
        for failure in failures:
            print(f"  - {failure}", file=sys.stderr)
        return 2
    print(
        f"[PASS] Flyway parity: {len(drift['slug_drift'])} baselined slug "
        f"differences, {len(drift['oracle_only_tables'])} Oracle-only and "
        f"{len(drift['pg_only_tables'])} PostgreSQL-only tables"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
