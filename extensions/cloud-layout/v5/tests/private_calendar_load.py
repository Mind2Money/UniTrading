"""Storage and data-path simulation only. No production DB, login, network or broker calls."""
from contextlib import closing
from datetime import date, timedelta
from pathlib import Path
import argparse
import json
import sqlite3
import tempfile
import time

from private_calendar_test import pc, QUERY, NOW, item, answer, chicago


def exercise(db, members):
    db.execute("PRAGMA journal_mode=WAL")
    db.execute('CREATE TABLE users(name TEXT PRIMARY KEY)')
    pc.schema(db)
    db.executemany("INSERT INTO users VALUES(?)", [('member%05d'%i,) for i in range(members)])
    db.commit()
    # 42 business-day labels spanning two months. Ten closes per account each day.
    days = [date(2026,11,1)+timedelta(days=i) for i in range(61)]
    days = [d.isoformat() for d in days if d.weekday() < 5][:42]
    rows = []
    for day in days:
        for j in range(10):
            n = 100000000000 + len(rows)
            r = item(n, day)
            r[2] = str(n + 1000)
            r[3] = ('MESH7','MNQH7','NQH7')[j%3]
            r[8] += 17003*j
            r[9] += 17003*j
            r[18] = r[22] = day
            rows.append(r)
    batches = [rows[i:i+35] for i in range(0,len(rows),35)]
    started = time.monotonic()
    for i in range(members):
        name = 'member%05d'%i
        for offset in range(3):
            scope = dict(QUERY, key='%064x'%(i*3+offset))
            for batch in batches:
                payload = dict(scope,action='push',generation=0,rows=batch)
                assert len(json.dumps(payload,separators=(',',':')).encode()) <= 16384
                with db:
                    status, result = pc.handle(db,NOW,name,payload,answer)
                    assert status == 200 and result['changed'] == len(batch), result
            payload = dict(scope,action='pull',after=0)
            count = 0
            while True:
                status, result = pc.handle(db,NOW,name,payload,answer)
                assert status == 200
                count += len(result['rows'])
                payload['after'] = result['after']
                if not result['more']:
                    break
            assert count == len(rows) and len(result['days']) == 42
            assert all(r[1:] == [10,7600000,0] for r in result['days'])
            with db:
                _, duplicate = pc.handle(db,NOW,name,dict(scope,action='push',generation=0,rows=batches[0]),answer)
                assert duplicate['changed'] == duplicate['conflicts'] == 0
        if (i+1)%100 == 0:
            print(i+1,'members',round(time.monotonic()-started,2),'seconds',flush=True)
    for table,expected in [('pc_account',members*3),('pc_day',members*3*42),('pc_close',members*3*420)]:
        assert db.execute('SELECT count(*) FROM '+table).fetchone()[0]==expected
        print(table,expected,flush=True)
    print('SQLite bytes incl indexes, excluding WAL',
          db.execute('pragma page_count').fetchone()[0]*db.execute('pragma page_size').fetchone()[0],flush=True)
    removed = 0
    while True:
        with db:
            n = pc.prune(db,chicago('2027-01-01T00:00:00'))
        removed += n
        if n < 2048:
            break
    assert removed == members*3*10*sum(d.startswith('2026-11') for d in days)
    assert db.execute('pragma quick_check').fetchone()[0]=='ok'
    print('November closures pruned',removed,'seconds',round(time.monotonic()-started,2),flush=True)


if __name__=='__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--members',type=int,default=1000)
    with tempfile.TemporaryDirectory() as root, closing(sqlite3.connect(Path(root)/'synthetic.db')) as db:
        exercise(db,parser.parse_args().members)
