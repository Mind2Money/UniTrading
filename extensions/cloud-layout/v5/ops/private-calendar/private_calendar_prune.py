"""Local maintenance only. Open the deployed SQLite DB without creating a new one."""
from contextlib import closing
import importlib.util
from pathlib import Path
import sqlite3
import sys
import time


def run(db_path, calendar, now, batch=2048):
    uri = db_path.resolve(strict=True).as_uri() + '?mode=rw'
    total = 0
    with closing(sqlite3.connect(uri, uri=True, timeout=30)) as db:
        while True:
            with db:
                db.execute("BEGIN IMMEDIATE")
                count = calendar.prune(db, now, limit=batch)
            total += count
            if count < batch:
                return total
            # Release the SQLite writer between batches, including very busy months.
            time.sleep(0.05)


if __name__ == '__main__':
    spec = importlib.util.spec_from_file_location('private_calendar', Path(__file__).with_name('private_calendar.py'))
    module = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    n = run(Path('/var/lib/utauth/accounts.db'), module, int(time.time()))
    print('Private calendar. Expired closes removed:', n)
