"""Temporary Flask/SQLite transport for the offline Kotlin integration test. No listener."""
import os, sys, base64, time, tempfile
from pathlib import Path
sys.path.insert(0,str(Path(__file__).resolve().parents[1]))
import service as s

with tempfile.TemporaryDirectory() as tmp:
    s.db_path = tmp + '/community.db'
    os.environ['UT_PINE_KEYS'] = tmp + '/keys'
    s.init()
    s.pine_provision()
    now=int(time.time())
    with s.connect() as db:
        for user in ('alice','bobby','carol'):
            db.execute("INSERT INTO users VALUES(?,?,?)",(user,'fixture',now+86400))
            sid=s.digest(user)
            db.execute("INSERT INTO sessions VALUES(?,?,?)",(sid,user,now+86400))
            s.device(db,sid,'windows',now)
    client=s.app.test_client()
    for index,line in enumerate(sys.stdin):
        user,op,body=line.rstrip().split(' ')
        response=client.post(s.prefix+op,data=base64.b64decode(body),headers={
            'Authorization':'Bearer '+user,'X-UT-IP':'fixture-'+user+'-'+str(index//18)})
        if op=='pine-seal' and response.status_code==200:
            with s.connect() as db:
                for source, blob, key in db.execute("SELECT source,sealed,wrapped FROM community_pine WHERE access!='open'"):
                    assert source is None and b'PrivateMarker' not in blob and len(key)==60
        print(response.status_code,base64.b64encode(response.data).decode(),flush=True)
