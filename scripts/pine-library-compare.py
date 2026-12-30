"""Prepare aligned 1-minute bars or compare Pine probe plots without network access."""

import argparse
import csv
from datetime import datetime, timezone
from decimal import Decimal, InvalidOperation
import math
from pathlib import Path
import sys


PRICES = ("open", "high", "low", "close")
PLOTS = ("UT_dema2", "UT_trima", "UT_atr2", "UT_er", "UT_cumulative", "UT_lookback")
MAX_BARS = 5000  # Same as MAX_PINE_BARS in the desktop runner.


def timestamp(value, local):
    if local:
        return int(value)
    if value.lstrip("-").isdigit():
        return int(value) * 1000
    stamp = datetime.fromisoformat(value.replace("Z", "+00:00"))
    if stamp.tzinfo is None or stamp.microsecond:
        raise ValueError("expected Unix seconds or ISO time with UTC offset")
    return int((stamp - datetime(1970, 1, 1, tzinfo=timezone.utc)).total_seconds()) * 1000


def price(value):
    number = Decimal(value)
    if (not number.is_finite() or abs(number) > Decimal("9223372036.854775807")
            or number != number.quantize(Decimal("1e-9"))):
        raise ValueError(f"invalid price or more than 9 decimal places: {value!r}")
    # The JVM runner infers the tick scale from the text. Remove redundant zeros.
    return number.normalize()


def sample(value):
    if value.lower() in ("", "na", "nan"):
        return None
    number = float(value)
    if not math.isfinite(number):
        raise ValueError(f"invalid plot value: {value!r}")
    return number


def read_rows(path, local=False):
    rows = []
    has_minute = False
    with path.open(encoding="utf-8-sig", newline="") as stream:
        reader = csv.reader(stream, strict=True)
        header = next(reader, [])
        names = [name.rsplit(":", 1)[-1].strip().lower() for name in header]
        columns = (("time_ms" if local else "time"), *PRICES, "UT_index", *PLOTS)
        for column in columns:
            if names.count(column.lower()) != 1:
                raise ValueError(f"{path}: expected exactly one {column} column")
        indices = [names.index(column.lower()) for column in columns]
        for row in reader:
            try:
                if len(rows) == MAX_BARS:
                    raise ValueError(f"desktop replay accepts up to {MAX_BARS} bars")
                if len(row) != len(header):
                    raise ValueError("missing or extra cells")
                cells = [row[i].strip() for i in indices]
                stamp = timestamp(cells[0], local)
                if stamp % 60000 or rows and stamp <= rows[-1][0]:
                    raise ValueError("expected increasing, minute-aligned timestamps")
                if rows and stamp - rows[-1][0] == 60000:
                    has_minute = True
                if Decimal(cells[5]) != len(rows):
                    raise ValueError("UT_index must start at zero and advance without gaps")
                o, h, low, c = map(price, cells[1:5])
                if not low <= min(o, c) <= max(o, c) <= h:
                    raise ValueError("invalid OHLC range")
                rows.append((stamp, (o, h, low, c), tuple(map(sample, cells[6:]))))
            except (ValueError, InvalidOperation, OverflowError) as exc:
                raise ValueError(f"{path}:{reader.line_num}: {exc}") from exc
    if not has_minute:
        raise ValueError(f"{path}: expected at least two consecutive 1-minute bars")
    missing = [name for i, name in enumerate(PLOTS) if all(row[2][i] is None for row in rows)]
    if missing and not local:
        raise ValueError(f"{path}: no finite reference observations for {', '.join(missing)}")
    return rows


def compare(reference, actual, atol, rtol):
    if len(reference) != len(actual):
        raise ValueError(f"bar counts differ: {len(reference)} vs {len(actual)}")
    for i, (expected, observed) in enumerate(zip(reference, actual)):
        if expected[:2] != observed[:2]:
            raise ValueError(f"bar {i}: timestamp or OHLC differs: {expected[:2]} vs {observed[:2]}")
    total = 0
    for i, name in enumerate(PLOTS):
        count = finite = 0
        first = ""
        for (stamp, _, expected), (_, _, observed) in zip(reference, actual):
            a, b = expected[i], observed[i]
            finite += a is not None
            if a == b or a is not None and b is not None and math.isclose(a, b, abs_tol=atol, rel_tol=rtol):
                continue
            count += 1
            if not first:
                first = f" first time_ms={stamp} reference={a} local={b}"
        total += count
        print(f"{name} finite={finite} mismatches={count}/{len(reference)}{first}")
    return int(total != 0)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    modes = parser.add_subparsers(required=True, dest="mode")
    prepare = modes.add_parser("prepare", help="extract chart candles for local replay")
    prepare.add_argument("chart", type=Path)
    prepare.add_argument("bars", type=Path)
    check = modes.add_parser("compare", help="verify time, prices and per-bar outputs")
    check.add_argument("chart", type=Path)
    check.add_argument("local", type=Path)
    check.add_argument("--atol", type=float, default=1e-8)
    check.add_argument("--rtol", type=float, default=1e-9)
    args = parser.parse_args()
    try:
        rows = read_rows(args.chart)
        if args.mode == "prepare":
            with args.bars.open("x", encoding="utf-8", newline="") as stream:
                writer = csv.writer(stream, lineterminator="\n")
                writer.writerow(("time_ms", *PRICES))
                for stamp, prices, _ in rows:
                    writer.writerow((stamp, *(format(v, "f") for v in prices)))
            print(f"Prepared {len(rows)} bars in {args.bars}")
            return 0
        if not all(math.isfinite(t) and t >= 0 for t in (args.atol, args.rtol)):
            raise ValueError("tolerances must be finite and nonnegative")
        return compare(rows, read_rows(args.local, local=True), args.atol, args.rtol)
    except (ValueError, csv.Error, OSError) as exc:
        print(exc, file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
