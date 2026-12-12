"""Run the desktop fixture in fresh JVMs and kill the writer at its snapshot rendezvous."""
import argparse
import json
import subprocess
import tempfile
import time
from pathlib import Path

parser = argparse.ArgumentParser()
parser.add_argument("java", type=Path)
parser.add_argument("classpath", type=Path, help="Text file containing the desktop test runtime classpath")
parser.add_argument("evidence", type=Path)
options = parser.parse_args()
entry = [str(options.java.resolve()), "-cp", options.classpath.read_text().strip(),
         "com.unitrading.chart.pine.NativeRecoveryProbe"]
results = []
options.evidence.mkdir(parents=True, exist_ok=True)
for mode in ("ledger-before", "ledger-after", "raw-before", "raw-after"):
    with tempfile.TemporaryDirectory(prefix="unitrading-recovery-") as directory:
        root = Path(directory)
        subprocess.run([*entry, "seed", directory], check=True, timeout=25)
        with (options.evidence / f"{mode}.log").open("w") as log:
            writer = subprocess.Popen([*entry, mode, directory], stdout=log, stderr=subprocess.STDOUT)
            try:
                deadline = time.monotonic() + 20
                marker = root / "writer-at-cut"
                while writer.poll() is None and time.monotonic() < deadline:
                    if marker.exists() and marker.read_text() == mode:
                        break
                    time.sleep(.02)
                else:
                    raise AssertionError(f"Writer did not reach {mode}. See its log.")
            finally:
                if writer.poll() is None:
                    writer.kill()
                code = writer.wait(timeout=10)
            assert code != 0
        reopened = subprocess.check_output([*entry, "inspect", directory], text=True, timeout=25).strip()
        values = dict(item.split("=", 1) for item in reopened.split(","))
        assert int(values["ledger"]) == (1 if mode == "ledger-after" else 0)
        assert int(values["rawClose"]) == (550525 if mode == "raw-after" else 550500)
        assert int(values["rawVolume"]) == (17 if mode == "raw-after" else 14)
        assert int(values["projection"]) == (3 if mode == "ledger-after" else 2)
        results.append({"stage": mode, "writer_exit": code, "reopened": values})
(options.evidence / "summary.json").write_text(json.dumps(results, indent=2) + "\n")
print("Recovered four killed writer processes from the expected persistent snapshots.")
