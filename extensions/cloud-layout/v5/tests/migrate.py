"""Run with v3/service.py or provide the path to the v3 service."""
import sys, tempfile, importlib.util, sqlite3, pathlib
def module(name,path):
    spec=importlib.util.spec_from_file_location(name,path)
    m=importlib.util.module_from_spec(spec);spec.loader.exec_module(m)
    return m
old=module('old',sys.argv[1] if len(sys.argv)>1 else 'v3/service.py')
v=module('release','v5/service.py')
with tempfile.TemporaryDirectory() as d:
    old.db_path=v.db_path=str(pathlib.Path(d)/'accounts.db')
    old.init()
    c=old.app.test_client()
    user={'name':'test_es','password':'example-long-test'}
    assert c.post('/ut/v1/register',data=user).status_code==201
    old.manage(['grant','test_es','60'])
    auth={'Authorization':'Bearer '+c.post('/ut/v1/login?remember=1',data=user).text}
    until=c.post('/ut/v1/check',headers=auth).text
    snap=b'UTL3'+b'X'*1024
    rev=c.post('/ut/v1/layout-save?name=ES&v=3',data=snap,headers=auth).text
    assert len(rev)==24
    with old.connect() as db:
        assert not db.execute("SELECT 1 FROM sqlite_master WHERE name='layout_meta'").fetchone()
        before=[db.execute("select * from "+table).fetchall() for table in ('users','sessions','layouts')]
    v.init();v.init()
    with v.connect() as db:
        assert before==[db.execute("select * from "+table).fetchall() for table in ('users','sessions','layouts')]
    c=v.app.test_client()
    assert c.post('/ut/v1/check',headers=auth).text==until
    assert rev in c.post('/ut/v1/layout-index',headers=auth).text
    assert c.post('/ut/v1/layout-get?name=ES&rev='+rev,headers=auth).data==snap
    assert c.post('/ut/v1/login',data=user).status_code==200
    print('v3 -> v5 upgrade and repeat OK')
