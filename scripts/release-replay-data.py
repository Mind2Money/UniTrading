"""Stage the verified v1.8.6 archive snapshot and check the files inside a release bundle."""

import argparse
import hashlib
from pathlib import Path
import shutil
import tempfile
from urllib.request import urlopen
from zipfile import ZIP_STORED, ZipFile


SNAPSHOT_URL = (
    "https://github.com/Mind2Money/UniTrading/releases/download/v1.8.6/"
    "UniTrading-1.8.6-windows-x64-with-replay-data.zip"
)
SNAPSHOT_SHA256 = "347f3c795aa4628415580eebc2cb6e92b4f7e1e01b7849e92a0c5a10510ea12e"
FILES = tuple(
    f"{product}_{period}.kxz"
    for product in ("ES", "NQ", "GC", "CL", "MES", "MNQ", "MGC", "MCL")
    for period in ("1min", "1day")
)


def stage(destination, snapshot):
    with tempfile.TemporaryDirectory() as temporary:
        if snapshot is None:
            snapshot = Path(temporary, "archive.zip")
            with urlopen(SNAPSHOT_URL, timeout=90) as source, snapshot.open("wb") as output:
                shutil.copyfileobj(source, output)
        with snapshot.open("rb") as source:
            if hashlib.file_digest(source, "sha256").hexdigest() != SNAPSHOT_SHA256:
                raise ValueError("Replay snapshot SHA-256 does not match the published bundle")
        destination.mkdir(parents=True, exist_ok=True)
        with ZipFile(snapshot) as archive:
            for name in FILES:
                with archive.open("UniTrading/replay-data/" + name) as source:
                    if source.read(8) != b"UTKXZ002":
                        raise ValueError(f"{name} does not have a KXZ v2 header")
                    with (destination / name).open("wb") as target:
                        target.write(b"UTKXZ002")
                        shutil.copyfileobj(source, target)
    print(f"Staged {len(FILES)} replay archives")


def verify(package, prefix, source, stored):
    with ZipFile(package) as archive:
        entries = [entry.filename for entry in archive.infolist() if entry.filename.startswith(prefix) and entry.filename.endswith(".kxz")]
        if sorted(entries) != sorted(prefix + name for name in FILES):
            raise ValueError(f"{package} must contain all {len(FILES)} KXZ files exactly once under {prefix}")
        for name in FILES:
            entry = archive.getinfo(prefix + name)
            if stored and entry.compress_type != ZIP_STORED:
                raise ValueError(f"{entry.filename} must be stored for Android AssetManager.openFd")
            with archive.open(entry) as bundled, (source / name).open("rb") as expected:
                if hashlib.file_digest(bundled, "sha256").digest() != hashlib.file_digest(expected, "sha256").digest():
                    raise ValueError(f"{entry.filename} differs from the staged snapshot")
    print(f"Verified {len(FILES)} replay archives in {package.name}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    staging = commands.add_parser("stage")
    staging.add_argument("destination", type=Path)
    staging.add_argument("--snapshot", type=Path)
    check = commands.add_parser("verify")
    check.add_argument("package", type=Path)
    check.add_argument("prefix")
    check.add_argument("source", type=Path)
    check.add_argument("--stored", action="store_true")
    arguments = parser.parse_args()
    if arguments.command == "stage":
        stage(arguments.destination, arguments.snapshot)
    else:
        verify(arguments.package, arguments.prefix.rstrip("/") + "/", arguments.source, arguments.stored)


if __name__ == "__main__":
    main()
