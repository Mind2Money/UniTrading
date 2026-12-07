"""Include the replay archives shipped in the v1.8.6 Windows distribution."""

from hashlib import sha256
from pathlib import Path
import shutil
import sys
from zipfile import ZipFile


PRIOR_RELEASE_SHA256 = "e5111d2848fca175b70d9140e6b1f72c074b17777d6125c1444b04f5e4625ade"
REPLAY_FILES = {
    f"{symbol}_{interval}.kxz"
    for symbol in ("ES", "NQ", "GC", "CL", "MES", "MNQ", "MGC", "MCL")
    for interval in ("1min", "1day")
}


def include_archives(source: Path, destination: Path) -> None:
    digest = sha256()
    with source.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    if digest.hexdigest() != PRIOR_RELEASE_SHA256:
        raise ValueError("The v1.8.6 replay source archive checksum differs")

    with ZipFile(source) as archive:
        members = {}
        for name in REPLAY_FILES:
            matches = [entry for entry in archive.namelist() if entry.endswith(f"/replay-data/{name}")]
            if len(matches) != 1:
                raise ValueError(f"Expected exactly one replay file: {name}")
            members[name] = matches[0]

        destination.mkdir(parents=True, exist_ok=True)
        for name, member in members.items():
            with archive.open(member) as readable, (destination / name).open("wb") as writable:
                shutil.copyfileobj(readable, writable)

    print(f"Included {len(members)} replay archives")


if __name__ == "__main__":
    include_archives(Path(sys.argv[1]), Path(sys.argv[2]))
