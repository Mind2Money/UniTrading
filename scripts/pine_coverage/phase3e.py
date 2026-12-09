"""Trace the pinned Pine audit and compare a captured TradingView dynamic-seed log."""

import argparse
from collections import Counter
from hashlib import sha256
import math
from pathlib import Path

from .report import read_csv, write_csv


def difference_ledger(baseline, candidate, destination):
    def keyed(folder, file, fields):
        source = read_csv(folder / file)
        keys = {tuple(row[field] for field in fields): row for row in source}
        if len(keys) != len(source):
            raise ValueError(f"Duplicate {file} identifiers in {folder}")
        return keys

    before = keyed(baseline, "matrix.csv", ("kind", "api"))
    after = keyed(candidate, "matrix.csv", ("kind", "api"))
    if before.keys() != after.keys() or keyed(baseline, "overloads.csv", ("overload_id",)).keys() != keyed(
            candidate, "overloads.csv", ("overload_id",)).keys():
        raise ValueError("Pinned API or declaration identifiers changed")
    def identity(row):
        return (row["kind"], row["api"], row["overload_id"], row["case_id"], row["classification"])

    prior = {identity(row): row for row in read_csv(baseline / "differences.csv") if row["scope"] == "indicator"}
    remaining = {identity(row): row for row in read_csv(candidate / "differences.csv") if row["scope"] == "indicator"}
    observations = {row["case_id"]: row for row in read_csv(candidate / "probe-results.csv")}
    rows = []
    for key in sorted(prior.keys() | remaining.keys()):
        old, current = prior.get(key), remaining.get(key)
        source = current or old
        api = (source["kind"], source["api"])
        observed = observations.get(source["case_id"], {})
        if old and current:
            status = "retained"
        elif current:
            status = "new_difference"
        elif observed.get("status") == "passed":
            status = "rechecked_passed"
        else:
            status = "unpaired_pending_review"
        rows.append({**{name: source[name] for name in ("namespace", "kind", "api", "overload_id", "case_id")},
                     "baseline": old["classification"] if old else "", "final_difference": current["classification"] if current else "",
                     "status": status, "baseline_detail": old["detail"] if old else "", "final_detail": current["detail"] if current else "",
                     "observed_status": observed.get("status", ""), "observed_classification": observed.get("classification", ""),
                     "api_baseline": before[api]["status"], "api_final": after[api]["status"],
                     "platform": after[api]["tradingview_verified"]})
    write_csv(destination, rows)
    print("Phase 3E differences", len(prior), len(remaining), dict(Counter(row["status"] for row in rows)))


class JavaRandomReference:
    def __init__(self, seed):
        self.state = seed ^ 0x5DEECE66D

    def bits(self, count):
        self.state = (self.state * 0x5DEECE66D + 11) & ((1 << 48) - 1)
        return self.state >> (48 - count)

    def draw(self):
        return ((self.bits(26) << 27) + self.bits(27)) / (1 << 53)


def compare_dynamic_math(capture):
    lines = capture.read_text(encoding="utf-8-sig").splitlines()
    samples = [line.split("UTMR1|", 1)[1].rstrip('"').split("|") for line in lines if "UTMR1|" in line]
    if len(samples) < 60:
        raise ValueError("At least 60 consecutive TradingView Pine Logs rows are required")
    base, late = JavaRandomReference(7), JavaRandomReference(1234)
    for i, row in enumerate(samples):
        if len(row) != 5 or int(row[0]) != i or int(row[1]) != (7 if i % 2 == 0 else 1234):
            raise ValueError(f"Invalid or non-contiguous row {i}")
        expected = base.draw()
        expected_late = late.draw() if i % 3 == 1 else math.nan
        for name, actual, reference in zip(("first", "second", "conditional"), map(float, row[2:]),
                                           (expected, expected, expected_late), strict=True):
            valid = math.isnan(actual) if math.isnan(reference) else math.isfinite(actual) and abs(actual - reference) <= 2e-15
            if not valid:
                raise ValueError(f"TradingView dynamic random mismatch on row {i}, {name}: {actual} versus {reference}")
    print(f"Dynamic Math {len(samples)} rows match the local seeded reference. Capture SHA-256 {sha256(capture.read_bytes()).hexdigest()}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    modes = parser.add_subparsers(dest="mode", required=True)
    difference = modes.add_parser("differences")
    for name in ("baseline", "candidate", "destination"):
        difference.add_argument(name, type=Path)
    modes.add_parser("math").add_argument("capture", type=Path)
    args = parser.parse_args()
    if args.mode == "differences":
        difference_ledger(args.baseline, args.candidate, args.destination)
    else:
        compare_dynamic_math(args.capture)


if __name__ == "__main__":
    main()
