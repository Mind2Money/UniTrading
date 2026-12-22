import sys,tempfile,unittest,json,concurrent.futures
from unittest.mock import patch
from pathlib import Path
sys.path.insert(0,str(Path(__file__).resolve().parents[1]))
import service as s

class SyncTest(unittest.TestCase):
    def setUp(self):
        temp=tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        s.db_path=temp.name+'/test'
        s.init()
        with s.connect() as db:
            for owner in ['alpha','bravo']:
                db.execute('INSERT INTO users VALUES(?,?,?)',(owner,'unused',4102444800))
            for key in ['alpha1','alpha2','bravo1']:
                db.execute('INSERT INTO sessions VALUES(?,?,?)',(s.digest(key),key[:-1],4102444800))
        self.body=b'UTL3'+b'0'*45

    def post(self,op,key='alpha1',data=None):
        return s.app.test_client().post('/ut/v1/'+op,data=self.body if data is None else data,
                headers={'Authorization':'Bearer '+key},environ_base={'REMOTE_ADDR':'127.0.0.'+key[-1]})

    def test_rolling(self):
        with patch.object(s.time,'time_ns',return_value=100000000000) as now:
            rev=self.post('layout-save?name=a&v=3').text
            op='layout-save-now?name=a&v=3&rev='
            rev=self.post(op+rev).text
            now.return_value+=10_000_000_000
            rev=self.post(op+rev,'alpha2').text
            self.assertEqual(24,len(rev))
            self.assertEqual(409,self.post(op+rev,'bravo1').status_code)
            now.return_value+=49_999_000_000
            s.init()
            res=self.post(op+rev)
            self.assertEqual((429,'1'),(res.status_code,res.headers.get('Retry-After')))
            self.assertEqual(200,self.post('layout-save?name=b&v=3').status_code)
            now.return_value+=1_000_000
            self.assertEqual(200,self.post(op+rev).status_code)
            self.assertEqual(429,self.post(op+rev).status_code)
    def test_parallel(self):
        def request(n):
            return self.post('layout-save-now?name=a&rev=stale','alpha'+str(n%2+1)).status_code
        with concurrent.futures.ThreadPoolExecutor(6) as pool:
            self.assertEqual([409]*2+[429]*4,sorted(pool.map(request,range(6))))
    def test_cache_scope(self):
        rev=self.post('layout-save?name=a&v=3').text
        op='layout-get?name=a&rev='+rev
        self.assertEqual(self.body,self.post(op).data)
        self.assertEqual('UNCHANGED',self.post(op+'&cached='+rev,'alpha2').text)
        self.assertEqual(409,self.post(op+'&cached='+rev,'bravo1').status_code)
        self.post('layout-save?name=a&rev='+rev)
        self.assertEqual(409,self.post(op+'&cached='+rev).status_code)
    def test_aliases(self):
        def alias(op,items,who='alpha1'):
            return self.post('subaccount-aliases',who,json.dumps(dict(op=op,items=items)))
        ids={c*64:'别名'+c for c in 'abc'}
        self.assertEqual(200,alias('save',ids).status_code)
        self.assertEqual(ids,json.loads(alias('load',dict.fromkeys(ids,''),'alpha2').text))
        self.assertEqual({},json.loads(alias('load',dict.fromkeys(ids,''),'bravo1').text))
        self.assertEqual(401,alias('save',ids,'absent1').status_code)
        self.assertEqual(400,alias('save',{'a'*64:'改名','bad':'x'}).status_code)
        self.assertEqual(400,alias('save',{'a'*64:'x'*31}).status_code)
        self.assertEqual({'a'*64:'别名a'},json.loads(alias('load',{'a'*64:''}).text))
        self.assertEqual('UT4\n',self.post('layout-index').text)
if __name__=='__main__':unittest.main()
