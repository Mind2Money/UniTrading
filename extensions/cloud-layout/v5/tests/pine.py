"""No listeners, no production database. Default uses Flask; --offline uses only stdlib."""
import ast, json, secrets, sys, tempfile, time, types, unittest
from pathlib import Path

root = Path(__file__).resolve().parents[1]
if '--offline' in sys.argv:
    sys.argv.remove('--offline')
    # Run the original SQLite schema, auth, rate limiting and handlers. Stub only the HTTP boundary.
    source = ast.parse((root/'service.py').read_text(encoding='utf8'))
    funcs = {'connect','init','device','digest','handle','pine','reply','pine_schema','social_schema'}
    source.body = [n for n in source.body if
        isinstance(n,ast.FunctionDef) and n.name in funcs or
        isinstance(n,ast.Assign) and getattr(n.targets[0],'id','')=='PINE_OPS' or
        isinstance(n,ast.Import) or isinstance(n,ast.ImportFrom) and n.module=='contextlib']
    for n in source.body:
        if isinstance(n,ast.FunctionDef):
            n.decorator_list = []
    s = types.ModuleType('handler')
    exec(compile(source,'service.py','exec'),vars(s))
    s.Response = lambda body,status,**kw: types.SimpleNamespace(text=body,status_code=status)
    def post(op, headers, data):
        s.request=types.SimpleNamespace(get_data=lambda:data,headers=headers,remote_addr='local',content_length=len(data))
        return s.handle(op)
else:
    sys.path.insert(0,str(root))
    import service as s
    def post(op,headers,data):
        return s.app.test_client().post('/ut/v1/'+op,headers=headers,data=data)

class PineTest(unittest.TestCase):
    def setUp(self):
        tmp=tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        s.db_path=tmp.name+'/test.db'
        s.init()
        self.tokens={u:secrets.token_hex(24) for u in ['alpha','bravo']}
        with s.connect() as db:
            for user,token in self.tokens.items():
                until=int(time.time())+600
                db.execute("INSERT INTO users VALUES(?,?,?)",(user,'unused',until))
                db.execute("INSERT INTO sessions VALUES(?,?,?)",(s.digest(token),user,until))
        self.doc=dict(access='open',title='趋势',source='//@version=6\nindicator("趋势")\nplot(close)')
    def api(self,op,data,user='alpha',status=200):
        token=self.tokens.get(user,'')
        response=post('pine-'+op,{'Authorization':'Bearer '+token},json.dumps(data).encode())
        self.assertEqual(status,response.status_code,op)
        return response.text
    def test_isolation(self):
        self.api('index',{},'guest',401)
        item=json.loads(self.api('publish',self.doc))
        self.assertTrue(item['mine'])
        self.api('publish',self.doc,status=409)
        other=self.api('index',{},'bravo')
        self.assertNotIn('alpha',other)
        self.assertNotIn('source',other)
        self.assertFalse(json.loads(other)['items'][0]['mine'])
        ref=dict(id=item['id'])
        self.assertEqual(self.doc['source'],self.api('get',ref,'bravo'))
        self.api('delete',ref,'bravo',404)
        self.api('delete',ref)
        self.api('get',ref,status=404)
    def test_formats(self):
        for bad in [dict(access='paid'),dict(access='encrypted'),dict(source=''),dict(title='x\n'),
                    dict(source='indicator("bad")'+'x'*262144),dict(source='\0indicator("")')]:
            self.api('publish',{**self.doc,**bad},status=400)
        for ident in [True,0,-1,2**63,[],None]:
            self.api('get',dict(id=ident),status=400)
        self.assertEqual([],json.loads(self.api('index',{}))['items'])
    def test_session(self):
        for pending,disabled in [(1,0),(0,1)]:
            with s.connect() as db:
                db.execute("INSERT OR REPLACE INTO access_state VALUES('alpha',?,?)",(pending,disabled))
            self.api('publish',self.doc,status=401)
        with s.connect() as db:
            db.execute("UPDATE sessions SET expiry=0")
        self.api('index',{},'bravo',401)
    def test_page_and_limit(self):
        with s.connect() as db:
            for i in range(31):
                db.execute("INSERT INTO community_pine(owner,title,access,source,created) VALUES('alpha',?,'open',?,1)",
                           (str(i),self.doc['source']))
        s.init()
        page=json.loads(self.api('index',{}))
        self.assertTrue(page['more'])
        self.assertEqual(30,len(page['items']))
        result=json.loads(self.api('index',dict(before=page['items'][-1]['id'])))
        self.assertEqual([1],[it['id'] for it in result['items']])
        self.assertFalse(result['more'])
        for _ in range(18):
            self.api('index',{})
        self.api('index',{},status=429)
if __name__=='__main__':
    unittest.main()
