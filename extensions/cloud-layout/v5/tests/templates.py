"""In-process Flask tests only. No listener, broker, or production credentials."""
import json,sys,secrets,time,tempfile,unittest
from pathlib import Path
from contextlib import closing
from concurrent.futures import ThreadPoolExecutor
sys.path.insert(0,str(Path(__file__).resolve().parents[1]))
import service as s

def fixture(folder):
    s.db_path=folder+'/test.db'
    s.init()
    tokens=[secrets.token_urlsafe(32) for _ in range(3)]
    with closing(s.connect()) as db, db:
        for user in ('demo_a','demo_b'):
            db.execute('INSERT INTO users VALUES(?,?,?)',(user,'disabled-local-password',int(time.time())+10000))
        for token,owner in zip(tokens,['demo_a','demo_a','demo_b']):
            db.execute('INSERT INTO sessions VALUES(?,?,?)',(s.digest(token),owner,int(time.time())+3600))
    return tokens

def cmd(op='list',name='',revision='',tool='TREND_LINE',settings=None):
    if op=='save' and settings is None:
        settings=dict(style={'width':2},levels=[],levels2=[],levels3=[],params={},hiddenIntervals=[],visibility={},position={})
    return dict(op=op,name=name,revision=revision,tool=tool,settings=settings)

def call(key,body,route='drawing-templates'):
    return s.app.test_client().post('/ut/v1/'+route,headers={'Authorization':'Bearer '+key},
        data=json.dumps(body).encode() if isinstance(body,dict) else body)

class PrivateTemplates(unittest.TestCase):
    def setUp(self):
        tmp=tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.win,self.phone,self.other=fixture(tmp.name)
    def submit(self,user,body,status=200):
        r=call(user,body)
        self.assertEqual(status,r.status_code)
        self.assertIn('no-store',r.headers['Cache-Control'])
        if status==200: return json.loads(r.data)['entries']
    def test_round_trip_and_isolation(self):
        first=self.submit(self.win,cmd('save','趋势'))[0]
        s.init()
        self.assertEqual([first],self.submit(self.phone,cmd()))
        self.assertEqual([],self.submit(self.phone,cmd(tool='RAY')))
        self.assertEqual([],self.submit(self.other,cmd()))
        self.submit(self.other,cmd('delete','趋势',first['revision']),409)
        second=self.submit(self.phone,cmd('save','趋势',first['revision']))[0]
        self.assertNotEqual(second['revision'],first['revision'])
        self.submit(self.win,cmd('delete','趋势',first['revision']),409)
        self.assertEqual([],self.submit(self.phone,cmd('delete','趋势',second['revision'])))
        self.assertEqual([],self.submit(self.win,cmd()))
        self.submit(self.win,cmd('save','趋势'))
        self.submit(self.phone,cmd('save','趋势',second['revision']),409)
    def test_parallel_writers_and_duplicate(self):
        first=self.submit(self.win,cmd('save','A'))[0]
        self.submit(self.phone,cmd('save','a'),409)
        def write(key): return call(key,cmd('save','A',first['revision'])).status_code
        with ThreadPoolExecutor(max_workers=2) as pool:
            self.assertEqual([200,409],sorted(pool.map(write,[self.win,self.phone])))
    def test_layout_sharing_excludes_private_presets(self):
        self.submit(self.win,cmd('save','private-name'))
        payload=b'UTL3'+b'x'*80
        rev=call(self.win,payload,'layout-save?name=Example&v=3').text
        self.assertEqual(24,len(rev))
        share=call(self.win,b'','layout-share?name=Example&rev='+rev).data
        self.assertEqual(payload,call(self.other,share,'layout-import').data)
        self.assertEqual([],self.submit(self.other,cmd()))
        self.assertNotIn('private-name',call(self.win,b'','layout-index').text)
        self.assertEqual(1,len(self.submit(self.win,cmd())))
    def test_unknown_revoked_disabled(self):
        self.submit('',cmd(),401)
        self.assertEqual(200,call(self.win,b'','logout').status_code)
        self.submit(self.win,cmd(),401)
        with closing(s.connect()) as db, db:
            db.execute('INSERT OR REPLACE INTO access_state VALUES(?,0,1)',('demo_a',))
        self.submit(self.phone,cmd('save','X'),401)
    def test_invalid_inputs_do_not_write(self):
        for body in [dict(cmd(),owner='demo_b'),cmd('save',' '),cmd('save','A',settings={'source':'text'}),cmd('delete','A'),cmd(tool=''),cmd('save','A\nB'),b'[]']:
            self.submit(self.win,body,400)
        self.submit(self.win,b'x'*131073,413)
        self.assertEqual([],self.submit(self.win,cmd()))
    def test_quota_and_rate_protection(self):
        with closing(s.connect()) as db,db:
            for i in range(100):
                db.execute('INSERT INTO drawing_templates VALUES(?,?,?,?,?,?)',('demo_a','TREND_LINE',str(i),str(i),secrets.token_hex(12),b'{}'))
        self.submit(self.win,cmd('save','new'),422)
        for _ in range(19): self.submit(self.win,cmd(tool='RAY'))
        self.submit(self.win,cmd(),429)

if __name__=='__main__':
    if '--bridge' in sys.argv:
        import base64
        with tempfile.TemporaryDirectory() as d:
            keys=fixture(d)
            for line in sys.stdin:
                side,raw=line.strip().split(' ',1)
                resp=call(keys[int(side)],base64.b64decode(raw))
                print(resp.status_code,base64.b64encode(resp.data).decode(),flush=True)
    else: unittest.main()
