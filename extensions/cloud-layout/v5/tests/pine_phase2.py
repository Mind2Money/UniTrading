"""Offline migration, authorization and failure-mode checks. No real users, key files or network."""
import base64, json, os, sqlite3, struct, sys, tempfile, time, unittest
from pathlib import Path
from unittest.mock import patch
from cryptography.hazmat.primitives.asymmetric import rsa
from cryptography.hazmat.primitives import serialization as ser
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import service as s

def program():
    # UTP1 evaluate indicator("Hi"), two statements are not needed to check the envelope.
    integer=lambda n: struct.pack('>I',n)
    string=lambda b: integer(len(b))+b
    line=integer(1)
    return (b'\0\0'+integer(1)+line+b'\4'+line+b'\x10'+string(b'indicator')+integer(1)
        +b'\0'+line+b'\4'+string(b'Hi')+integer(1)+b'\0')

class Vault(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.rsa=rsa.generate_private_key(65537,2048)
        cls.client_key=s.b64(cls.rsa.public_key().public_bytes(ser.Encoding.DER,ser.PublicFormat.SubjectPublicKeyInfo))
    def setUp(self):
        tmp=tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        s.db_path=tmp.name+'/accounts.db'
        env=patch.dict(os.environ,UT_PINE_KEYS=tmp.name+'/keys')
        env.start()
        self.addCleanup(env.stop)
        with sqlite3.connect(s.db_path) as db:
            db.execute("""CREATE TABLE community_pine(id INTEGER PRIMARY KEY AUTOINCREMENT,owner TEXT NOT NULL,
                title TEXT NOT NULL,access TEXT NOT NULL CHECK(access='open'),source TEXT NOT NULL,created INTEGER NOT NULL,UNIQUE(owner,title))""")
            db.execute("INSERT INTO community_pine VALUES(7,'anna','OLD','open','old text',1)")
            db.execute("INSERT INTO community_pine VALUES(25,'anna','Gone','open','gone',2)")
            db.execute("DELETE FROM community_pine WHERE id=25")
        s.init()
        s.init()
        s.pine_provision()
        self.http=s.app.test_client()
        self.now=int(time.time())
        with s.connect() as db:
            for name in ('anna','bert','candice'):
                db.execute("INSERT INTO users VALUES(?,?,?)",(name,'test',self.now+10000))
                db.execute("INSERT INTO sessions VALUES(?,?,?)",(s.digest(name),name,self.now+10000))
                s.device(db,s.digest(name),'android',self.now)
        self.data=dict(access='invite',engine=1,title='Hi',program=s.b64(program()))
        self.license=dict(id=26,client=self.client_key,challenge=s.b64(os.urandom(32)))
    def post(self,op,data,user='anna',status=200):
        response=self.http.post(s.prefix+'pine-'+op,data=json.dumps(data),
            headers={'Authorization':'Bearer '+user,'X-UT-IP':user})
        self.assertEqual(status,response.status_code,op)
        self.assertEqual('no-store',response.headers.get('Cache-Control'))
        return response.get_data(as_text=True)
    def test_migration_and_isolation(self):
        self.assertEqual('old text',self.post('get',dict(id=7)))
        self.assertEqual(26,json.loads(self.post('seal',self.data))['id'])
        self.post('seal',self.data,status=409)
        self.assertEqual(1,len(json.loads(self.post('index',{}))['items']))
        self.post('get',dict(id=26),status=404)
        self.post('delete',dict(id=26),'bert',404)
        self.post('license',self.license,'bert',403)
        self.post('license',self.license,'unknown',401)
        self.post('license',self.license)
        with s.connect() as db:
            source,packet,wrapped=db.execute('SELECT source,sealed,wrapped FROM community_pine WHERE id=26').fetchone()
            self.assertIsNone(source)
            self.assertNotIn(program(),packet)
            self.assertEqual(len(wrapped),60)
    def test_author_grants_and_device(self):
        self.post('seal',self.data)
        grant=dict(id=26,username='BERT',days=1)
        self.post('grant',grant,'candice',403)
        self.post('grant',dict(grant,username='absent'),status=422)
        self.post('grant',dict(grant,days=True),status=400)
        self.post('grant',grant)
        self.post('members',dict(id=26),'bert',403)
        with s.connect() as db:
            db.execute('UPDATE pine_members SET expires=?',(self.now+45,))
        license=json.loads(self.post('license',self.license,'bert'))
        self.assertEqual(self.now+45,license['expires'])
        with s.connect() as db:
            db.execute('UPDATE pine_members SET expires=?',(self.now-1,))
        self.post('license',self.license,'bert',403)
        self.post('grant',dict(grant,days=0))
        with s.connect() as db:
            db.execute('DELETE FROM devices WHERE sid=?',(s.digest('bert'),))
        self.post('license',self.license,'bert',401)
        self.post('delete',dict(id=26))
        with s.connect() as db:
            self.assertEqual(0,db.execute('SELECT count(*) FROM pine_members').fetchone()[0])
    def test_fail_closed(self):
        for raw in (b'',program()[:-1],program()+b'!',b'x'*100,program()[:7]+b'\xff'*30):
            self.post('seal',dict(self.data,program=s.b64(raw)),status=400)
        self.post('seal',dict(self.data,source='secret'),status=400)
        self.post('seal',dict(self.data,engine=2),status=400)
        self.post('publish',dict(title='Hi',source='indicator("Hi")',access='protected'),status=400)
        self.post('seal',dict(self.data,access='protected'))
        self.post('license',self.license,'bert')
        self.post('license',dict(self.license,client='?'),'bert',400)
        self.post('license',dict(self.license,challenge='?'),'bert',400)
        with s.connect() as db:
            db.execute("UPDATE community_pine SET sealed=? WHERE id=26",(b"invalid",))
        self.post('license',self.license,'bert',503)
        os.remove(s.pine_key_path())
        self.post('license',self.license,'bert',503)
        with self.assertRaises(SystemExit): s.pine_provision()
        self.assertEqual('old text',self.post('get',dict(id=7)))
    def test_legacy_empty_deleted_sequence(self):
        # Repeat migration after deleting the final legacy script.
        with s.connect() as db:
            db.execute('DROP TABLE community_pine')
            db.execute("CREATE TABLE community_pine(id INTEGER PRIMARY KEY AUTOINCREMENT,owner,title,access,source,created)")
            db.execute("INSERT INTO community_pine VALUES(90,'a','b','open','c',3)")
            db.execute('DELETE FROM community_pine')
        s.init()
        self.assertEqual(91,json.loads(self.post('seal',self.data))['id'])

if __name__=='__main__': unittest.main(verbosity=2)
