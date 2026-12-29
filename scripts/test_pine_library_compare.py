"""Synthetic CSV format tests. No reference observations from TradingView are bundled."""

import csv
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest


TOOL = Path(__file__).with_name("pine-library-compare.py")
COLUMNS = ["open", "high", "low", "close", "UT_index", "UT_dema2", "UT_trima", "UT_atr2",
           "UT_er", "UT_cumulative", "UT_lookback"]


class PineLibraryCompareTest(unittest.TestCase):
    def setUp(self):
        folder = TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.chart = Path(folder.name) / "reference.csv"
        self.local = Path(folder.name) / "output.csv"
        self.bars = Path(folder.name) / "bars.csv"
        self.data = [
            ["0", "10", "12", "9", "11.000000001", "0", "11", "", "2", "na", "10", "11"],
            ["60", "11", "13", "10", "12", "1", "12", "11", "3", "1", "22", "11"],
        ]
        self.actual = [["0", *self.data[0][1:]], ["60000", *self.data[1][1:]]]

    def command(self, *args, expected=0):
        result = subprocess.run([sys.executable, str(TOOL), *args], capture_output=True, text=True)
        self.assertEqual(result.returncode, expected, result.stdout + result.stderr)
        return result.stdout + result.stderr

    def write(self, columns=COLUMNS):
        with self.chart.open("w", encoding="utf-8-sig", newline="") as stream:
            csv.writer(stream).writerows([["Time", *columns], *self.data])
        with self.local.open("w", encoding="utf-8", newline="") as stream:
            csv.writer(stream).writerows([["time_ms", *COLUMNS], *self.actual])

    def check(self, expected=2, *args):
        self.write()
        return self.command("compare", self.chart, self.local, *args, expected=expected)

    def test_prepare_uses_utc_and_preserves_prices(self):
        self.data[0][0] = "1970-01-01T08:00:00+08:00"
        self.data[0][1] = "10.000000000000"
        self.data[1][0] = "1970-01-01T00:01:00Z"
        self.write(["Probe: " + c if c.startswith("UT_") else c for c in COLUMNS])
        self.command("prepare", self.chart, self.bars)
        self.assertEqual(self.bars.read_text(encoding="utf-8"),
                         "time_ms,open,high,low,close\n0,10,12,9,11.000000001\n60000,11,13,10,12\n")
        self.command("prepare", self.chart, self.bars, expected=2)

    def test_warmup_and_tolerances(self):
        self.actual[0][7] = "NaN"
        self.actual[0][6] = "11.000000005"
        self.assertIn("UT_trima finite=1 mismatches=0/2", self.check(0))
        self.assertIn("UT_dema2 finite=2 mismatches=1/2", self.check(1, "--atol", "0", "--rtol", "0"))
        self.actual[0][7] = "0"
        self.assertIn("first time_ms=0", self.check(1))
        self.assertIn("tolerances", self.check(2, "--rtol", "inf"))

    def test_rejects_misaligned_data_before_comparing(self):
        self.actual[1][3] = "9"
        self.assertIn("OHLC differs", self.check())
        self.actual[1][3] = "10"
        self.actual[0][0], self.actual[1][0] = "60000", "120000"
        self.assertIn("timestamp", self.check())
        self.actual[1][0] = "60000"
        self.assertIn("increasing", self.check())
        self.data[0][5] = "42"
        self.assertIn("UT_index", self.check())

    def test_requires_complete_finite_reference_columns(self):
        self.write(COLUMNS[:-1] + ["UT_er"])
        self.assertIn("exactly one", self.command("compare", self.chart, self.local, expected=2))
        self.data[1][9] = "na"
        self.assertIn("no finite reference", self.check())
        self.data[1][9] = "inf"
        self.assertIn("invalid plot", self.check())
        self.data[1][9] = "1"
        self.data[0][4] = "11.0000000001"
        self.assertIn("invalid price", self.check())

    def test_does_not_ignore_unmatched_or_missing_bars(self):
        self.actual.append(["120000", *self.data[1][1:5], "2", *self.data[1][6:]])
        self.assertIn("bar counts differ", self.check())
        self.actual.pop()
        self.actual[1][9] = ""
        self.assertIn("UT_er finite=1 mismatches=1/2", self.check(1))


if __name__ == "__main__":
    unittest.main()
