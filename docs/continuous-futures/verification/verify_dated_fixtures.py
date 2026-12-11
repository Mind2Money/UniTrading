"""Exercise the independent dated-input validator with synthetic values for the four supported products."""
import argparse
import csv
from decimal import Decimal
from pathlib import Path
import subprocess

parser = argparse.ArgumentParser()
parser.add_argument("java", type=Path)
parser.add_argument("classpath", type=Path)
parser.add_argument("output", type=Path)
args = parser.parse_args()
source = Path(__file__).with_name("VerifyTradovateMonths.java").resolve()
cp = args.classpath.read_text().strip()
roots = (("ES", 50), ("MES", 5), ("NQ", 20), ("MNQ", 2))
sessions = [
    ("2026-09-11", "2026-09-10T22:00:00Z", "2026-09-11T21:00:00Z"),
    ("2026-09-14", "2026-09-13T22:00:00Z", "2026-09-14T21:00:00Z"),
    ("2026-12-11", "2026-12-10T23:00:00Z", "2026-12-11T19:00:00Z"),
    ("2026-12-14", "2026-12-13T23:00:00Z", "2026-12-14T22:00:00Z"),
]

def write(path, fields, rows):
    with path.open("w", newline="") as out:
        w = csv.writer(out)
        w.writerow(fields)
        w.writerows(rows)

for i, (root, point) in enumerate(roots, start=1):
    product = 100 + i
    ids = [i * 1000 + j for j in (1, 2, 3)]
    original = Decimal(5000 if root in {"ES", "MES"} else 20000)
    target = args.output / root
    inputs, projected = target / "fixture", target / "projection"
    inputs.mkdir(parents=True, exist_ok=True)
    write(inputs / "months.csv", ["product_id","maturity_id","contract_id","symbol","expiration_date","tick_size","point_value"], [
        (product, id + 500, id, root + name, expires, "0.25", point)
        for id, name, expires in zip(ids, ("U6", "Z6", "H7"), ("2026-09-18","2026-12-18","2027-03-19"))
    ])
    write(inputs / "sessions.csv", ["trade_date","opens_at","closes_at"], sessions)
    write(inputs / "references.csv", ["contract_id","trade_date","type","price","observed_at","market_available_at"], [
        (ids[0], "2026-09-11", "DAILY_CLOSE", original, "2026-09-11T21:01:00Z", ""),
        (ids[1], "2026-09-11", "DAILY_CLOSE", original + 40, "2026-09-11T21:01:00Z", ""),
        (ids[1], "2026-12-11", "DAILY_CLOSE", original + 70, "2026-12-11T19:01:00Z", ""),
        (ids[2], "2026-12-11", "DAILY_CLOSE", original + 120, "2026-12-11T19:01:00Z", ""),
    ])
    stamps = ("2026-09-11T20:59:00Z", "2026-09-13T22:00:00Z", "2026-12-11T18:59:00Z", "2026-12-13T23:00:00Z")
    inputs_expected = [original+j for j in (0,40,70,120)]
    leg_data = [(ids[k], stamp, value) for k, stamp, value in zip((0,1,1,2),stamps,inputs_expected)]
    leg_data.extend([(ids[0],stamps[1],original-10),(ids[1],stamps[3],original+71)])
    write(inputs / "bars.csv", ["contract_id","bar_open","open","high","low","close","volume"], [
        (id, stamp, value, value + Decimal("0.25"), value - Decimal("0.25"), value, 10) for id,stamp,value in leg_data
    ])
    log = subprocess.check_output([str(args.java.resolve()), "-cp", cp, str(source), str(inputs.resolve()), root,
                                   "1", "2026-12-15T00:00:00Z", str(projected.resolve())], text=True, timeout=30)
    (target / "validation.txt").write_text(log)
    for filename, expected in (("unadjusted.csv", inputs_expected),
                               ("back-adjusted.csv", [v + adjust for v, adjust in zip(inputs_expected, (90,50,50,0))])):
        with (projected / filename).open() as file:
            rows = list(csv.DictReader(file))
        assert [Decimal(row["close"]) for row in rows] == expected
        assert [int(row["volume"]) for row in rows] == [10] * 4
    assert "overlap_timestamps=2" in log and "adjustment_complete=true" in log
    print(root + " synthetic dated-contract projection matches the independent reference.")
