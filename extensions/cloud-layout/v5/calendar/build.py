"""Build a zip application from source, with the same Flask route as service.py."""
from pathlib import Path
import hashlib
import json
import sys
from zipfile import ZIP_DEFLATED, ZipFile

here=Path(__file__).resolve().parent
def route(source):
    start=source.index("# BEGIN UNITRADING CME CALENDAR V1")
    stop=source.index("@app.post(prefix+'<action>')",start)
    return source[start:stop].encode()


def build(target):
    payload={p:(here/p).read_bytes() for p in ("cme_sync.py","unitrading-cme.service","unitrading-cme.timer")}
    payload["route.inc"]=route((here.parent/"service.py").read_text())
    checks={k:hashlib.sha256(v).hexdigest() for k,v in payload.items()}
    with ZipFile(target,"w",ZIP_DEFLATED) as z:
        z.write(here/"install.py","__main__.py")
        z.write(here/"README.md","README.md")
        for k,v in payload.items():
            z.writestr(k,v)
        z.writestr("manifest.json",json.dumps(checks,sort_keys=True))
    with ZipFile(target) as z:
        assert z.testzip() is None


if __name__=="__main__":
    build(sys.argv[1])
