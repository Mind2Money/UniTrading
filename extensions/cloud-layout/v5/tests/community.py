"""Community P0: isolated clients, temporary SQLite, no external network."""
import concurrent.futures
from contextlib import closing
import sys, tempfile, unittest
sys.path.insert(0,'v5')
import service as s

TEMP = 'first-local-only'
NEW = 'local-private-password'
class CommunityTest(unittest.TestCase):
    def setUp(self):
        tmp=tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        s.db_path=tmp.name+'/db'
        s.init()
        s.invite_many([('alpha',TEMP)])
    def post(self,action,token='',data=None,status=200,host='127.0.0.1'):
        response=s.app.test_client().post('/ut/v1/'+action,data=data,
            headers={'Authorization':'Bearer '+token},environ_base={'REMOTE_ADDR':host})
        self.assertEqual(status,response.status_code,action.split('?')[0])
        return response.text
    def login(self,op='activate',name='alpha',platform='windows'):
        return self.post(op,data=dict(name=name,password=TEMP if op=='activate' else NEW,
                         new_password=NEW,platform=platform))
    def test_activation_and_reset(self):
        f=dict(name='alpha',password=TEMP)
        self.post('register',data=f,status=403)
        self.assertEqual('CHANGE_REQUIRED',self.post('login',data=f))
        self.post('activate',data=dict(f,new_password=TEMP),status=400)
        with closing(s.connect()) as db:
            self.assertEqual(0,db.execute('SELECT count(*) FROM sessions').fetchone()[0])
        win=self.login()
        self.post('login',data=f,status=401)
        self.post('activate',data=dict(f,new_password=NEW),status=401)
        s.invite_many([('alpha',TEMP)],reset=True)
        self.post('layout-index',win,status=401)
        android=self.login(platform='android')
        s.manage(['suspend','alpha'])
        self.post('layout-index',android,status=401)
        self.post('login',data=dict(name='alpha',password=NEW),status=401)
    def test_bulk_atomic(self):
        with self.assertRaises(SystemExit):
            s.invite_many([('bravo',TEMP),('alpha',TEMP)])
        with closing(s.connect()) as db:
            self.assertEqual([('alpha',)],db.execute('SELECT name FROM users').fetchall())
    def test_two_first_logins(self):
        def claim(_):
            return s.app.test_client().post('/ut/v1/activate',data=dict(name='alpha',password=TEMP,new_password=NEW)).status_code
        with concurrent.futures.ThreadPoolExecutor(2) as pool:
            self.assertEqual([200,401],sorted(pool.map(claim,range(2))))
    def test_devices_isolated(self):
        win=self.login()
        phone=self.login('login',platform='android')
        s.invite_many([('bravo',TEMP)])
        other=self.login(name='bravo')
        rows=self.post('devices',phone)
        self.assertNotIn(win,rows)
        self.assertNotIn(s.digest(win),rows)
        local,remote=[row.split('\t') for row in rows.splitlines()[1:]]
        self.assertEqual(('android','1','windows','0'),(local[1],local[-1],remote[1],remote[-1]))
        self.post('device-revoke',phone,dict(id=local[0]),404)
        self.post('device-revoke',other,dict(id=remote[0]),404)
        self.post('device-revoke',phone,dict(id=remote[0]))
        self.post('layout-index',win,status=401)
        self.assertEqual(2,len(self.post('devices',phone).splitlines()))
        self.post('logout',phone)
        self.post('devices',phone,status=401)
    def test_favorites_sharing_and_history(self):
        win=self.login()
        phone=self.login('login',platform='android')
        s.invite_many([('bravo',TEMP)])
        other=self.login(name='bravo')
        name='?name=ES&rev='
        a,b=b'UTL3'+b'a'*66,b'UTL3'+b'b'*67
        first=self.post('layout-save'+name+'&v=3',win,a)
        key=name+first
        self.post('layout-migrate-stars',win,b'ES\nNQ')
        self.assertEqual('1',self.post('layout-index',phone).splitlines()[1].split('\t')[6])
        self.post('layout-favorite'+key+'&on=0',phone)
        self.assertEqual('0',self.post('layout-index',win).splitlines()[1].split('\t')[6])
        self.assertEqual('UT4\n',self.post('layout-index',other))
        self.post('layout-favorite'+key+'&on=1',other,status=409)
        code=self.post('layout-share'+key,phone)
        self.assertEqual(a.decode(),self.post('layout-import',other,code))
        second=self.post('layout-save'+key+'&v=3',win,b)
        self.post('layout-import',other,code,404)
        self.post('layout-restore'+key+'&source='+first,phone,status=409)
        self.assertIn(first,self.post('layout-history'+name+second,phone))
        third=self.post('layout-restore'+name+second+'&source='+first,phone)
        self.assertNotIn(third,[first,second])
        self.assertEqual(a.decode(),self.post('layout-get'+name+third,win))
        self.assertIn(second,self.post('layout-history'+name+third,win))
    def test_lifecycle(self):
        key='?name=MNQ&rev='
        win=self.login()
        rev=''
        for i in range(6):
            rev=self.post('layout-save'+key+rev+'&v=3',win,b'UTL3'+bytes([i])*70)
        self.assertEqual(4,len(self.post('layout-history'+key+rev,win).splitlines()))
        self.post('layout-favorite'+key+rev+'&on=1',win)
        new=self.post('layout-rename'+key+rev+'&dest=Gold',win)
        self.assertEqual(['1','3'],self.post('layout-index',win).splitlines()[1].split('\t')[-2:])
        self.post('layout-delete?name=Gold&rev='+new,win)
        with closing(s.connect()) as db:
            for table in ('stars','versions','layouts','layout_meta'):
                self.assertEqual(0,db.execute('SELECT count(*) FROM '+table).fetchone()[0])
    def test_invite_upgrade(self):
        self.login()
        with closing(s.connect()) as db,db:
            db.execute('DELETE FROM access_state')
            db.execute('CREATE TABLE invitations(name TEXT PRIMARY KEY,code_hash TEXT,disabled INTEGER)')
            db.execute('INSERT INTO invitations VALUES("alpha",NULL,0)')
            for name,code,off in [('pending','legacy',0),('paused',None,1)]:
                db.execute('INSERT INTO users(name,pw) VALUES(?,?)',(name,s.hasher.hash(TEMP)))
                db.execute('INSERT INTO invitations VALUES(?,?,?)',(name,code,off))
        s.init();s.init()
        self.assertEqual(43,len(self.login('login')))
        for name in ('pending','paused'):
            self.post('login',data=dict(name=name,password=TEMP),status=401)
        s.invite_many([('pending',TEMP)],reset=True)
        self.login(name='pending')
        s.init()
        self.login('login',name='pending')

if __name__=='__main__':unittest.main(verbosity=2)
