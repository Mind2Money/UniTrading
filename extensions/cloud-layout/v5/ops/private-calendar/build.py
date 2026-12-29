"""Build a self-contained upgrade archive. No deployment or database I/O."""
import hashlib
import json
from pathlib import Path
import sys
import zipfile

HERE = Path(__file__).resolve().parent
NAME = 'UniTrading-PR55-PrivateCalendar-KeepDB.zip'


def build(dest):
    files = {s: (HERE / s).read_bytes() for s in
             ('private_calendar_prune.py', 'utauth-private-calendar.service',
              'utauth-private-calendar.timer', 'README.md')}
    files['__main__.py'] = (HERE / 'install.py').read_bytes()
    files['private_calendar.py'] = (HERE.parents[1] / 'private_calendar.py').read_bytes()
    for name, data in files.items():
        if name.endswith('.py'):
            compile(data, name, 'exec')
    files['manifest.json'] = (json.dumps({s: hashlib.sha256(v).hexdigest() for s, v in files.items()},
                                         sort_keys=True, indent=2) + '\n').encode()
    dest.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(dest, 'w', compression=zipfile.ZIP_DEFLATED) as out:
        for name, data in sorted(files.items()):
            info = zipfile.ZipInfo(name, (2026, 12, 27, 0, 0, 0))
            info.external_attr = 0o100600 << 16
            out.writestr(info, data, compress_type=zipfile.ZIP_DEFLATED)
    with zipfile.ZipFile(dest) as z:
        assert z.testzip() is None and all(z.read(name) == payload for name, payload in files.items())
    print(dest, dest.stat().st_size, hashlib.sha256(dest.read_bytes()).hexdigest())


if __name__ == '__main__':
    build(Path(sys.argv[1]) / NAME)
