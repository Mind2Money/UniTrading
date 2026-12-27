"""Private calendar regression. All tokens, fills and accounts are synthetic."""
import json
import sqlite3
import sys
import tempfile
import unittest
from contextlib import closing
from datetime import datetime
from pathlib import Path
from unittest.mock import patch
from zoneinfo import ZoneInfo

sys.path.insert(0,str(Path(__file__).resolve().parents[1]))
import private_calendar as pc

CHICAGO = ZoneInfo('America/Chicago')


def chicago(stamp):
    return int(datetime.fromisoformat(stamp).replace(tzinfo=CHICAGO).timestamp())


NOW = chicago('2026-12-31T23:59:59')
QUERY = dict(op='privateCalendar',v=1,key='a'*64,channel='TDV',ccy='USD')


def item(i=1, day='2026-12-18', entry=None, exit=None):
    a = str(i * 2)
    b = str(i * 2 + 1)
    return [day,'pair-'+a,'','MNQH7',1,100,2100000,2100100,
            chicago(entry or day+'T11:00:00')*1000,chicago(exit or day+'T11:05:00')*1000,
            2000000,1240000,760000,True,'TDV_PAIR',a,a+'1',100,None,b,b+'1',100,None,1,-1]


def answer(body, status=200):
    return status,json.loads(body) if status==200 else body


class Calendar(unittest.TestCase):
    def setUp(self):
        self.db = sqlite3.connect(':memory:')
        self.addCleanup(self.db.close)
        self.db.execute('CREATE TABLE users(name TEXT PRIMARY KEY)')
        self.db.executemany('INSERT INTO users VALUES(?)', [('alice',),('bob',)])
        pc.schema(self.db)
        self.now = NOW

    def call(self, action='pull', owner='alice', status=200, **extra):
        data = dict(QUERY, action=action)
        data.update({'after':0} if action=='pull' else {'generation':0})
        data.update(extra)
        with self.db:
            code,result = pc.handle(self.db,self.now,owner,data,answer)
        self.assertEqual(status,code,result)
        return result

    def push(self,*rows,**extra):
        return self.call('push',rows=list(rows),**extra)

    def test_round_trip_and_private_keys(self):
        r = item()
        self.assertEqual(1,self.push(r)['changed'])
        pc.schema(self.db)
        self.assertEqual(0,self.push(r)['changed'])
        self.assertEqual([r],self.call()['rows'])
        self.assertEqual([],self.call(key='b'*64)['rows'])
        self.assertEqual([],self.call(owner='bob')['rows'])
        self.call(ccy='GBP',status=409)
        self.call(channel='RITHMIC',status=409)
        self.call(author='bob',status=400)
        self.call(public=True,status=400)
        self.assertEqual(1,self.push(r,owner='bob')['changed'])
        self.db.execute("DELETE FROM users WHERE name='alice'")
        self.assertEqual([],self.call()['rows'])
        self.assertEqual([r],self.call(owner='bob')['rows'])
        for table in ('pc_account','pc_symbol','pc_close','pc_day'):
            self.assertEqual(1,self.db.execute('SELECT count(*) FROM '+table).fetchone()[0])

    def test_month_boundary_in_chicago_and_entry_evidence(self):
        nov = item(1,'2026-11-30')
        dec = item(2,'2026-12-01',entry='2026-11-24T10:00:00',exit='2026-11-30T17:01:00')
        dec[18],dec[22] = '2026-11-24','2026-12-01'
        self.assertEqual(2,self.push(nov,dec)['changed'])
        self.assertEqual(0,pc.prune(self.db,self.now))
        self.now += 1
        self.assertEqual('2026-12-01',self.call()['first'])
        self.assertEqual('2027-01-31',self.call()['last'])
        self.assertEqual([dec],self.call()['rows'])
        self.assertEqual(1,self.push(nov)['expired'])
        self.assertEqual(1,pc.prune(self.db,self.now,limit=1))
        self.assertEqual(0,pc.prune(self.db,self.now))
        self.assertEqual(1,self.db.execute('SELECT count(*) FROM pc_day').fetchone()[0])
        self.assertEqual([dec],self.call()['rows'])
        self.now = chicago('2027-02-01T00:00:00')
        self.assertEqual(1,pc.prune(self.db,self.now))
        for table in ('pc_close','pc_day','pc_symbol'):
            self.assertEqual(0,self.db.execute('SELECT count(*) FROM '+table).fetchone()[0])
        self.assertEqual([],self.call()['days'])
        self.assertEqual(2,self.push(nov,dec)['expired'])
        self.assertEqual(2,self.call()['after'])

    def test_month_lengths_dst_and_leap_year(self):
        for stamp, first, last in [
                ('2024-02-29T23:59:59','2024-01-01','2024-02-29'),
                ('2024-03-01T00:00:00','2024-02-01','2024-03-31'),
                ('2026-03-08T03:01:00','2026-02-01','2026-03-31'),
                ('2026-11-01T01:01:00','2026-10-01','2026-11-30')]:
            self.assertEqual((first,last),tuple(d.isoformat() for d in pc.window(chicago(stamp))))

    def test_late_fee_pending_and_correction_conflict(self):
        known = item()
        missing = known.copy()
        missing[11:13] = [None,None]
        self.assertEqual(1,self.push(missing)['changed'])
        self.assertEqual([[known[0],1,None,1]],self.call()['days'])
        self.assertEqual(1,self.push(known)['changed'])
        self.assertEqual(0,self.push(missing)['changed'])
        modified = known.copy()
        modified[11:13] = [1300000,700000]
        self.assertEqual(1,self.push(modified)['conflicts'])
        self.assertEqual([known],self.call(after=1)['rows'])
        self.assertEqual([],self.call(after=2)['rows'])
        self.assertEqual([[known[0],1,760000,0]],self.call()['days'])

    def test_statement_enrichment_without_reallocating(self):
        evidence = item()
        imported = evidence.copy()
        imported[1] = 'broker-alias'
        imported[14] = 'STATEMENT'
        self.push(imported)
        evidence[22] = evidence[0]
        self.assertEqual(1,self.push(evidence)['changed'])
        self.assertEqual(0,self.push(imported)['changed'])
        self.assertEqual([evidence],self.call()['rows'])

    def test_split_allocations_alias_and_mismatched_fill(self):
        a,b,c = item(1),item(2),item(3)
        a[17] = 200
        b[15:19] = c[15:19] = a[15:19]
        wrong = b.copy()
        wrong[16] = '99'
        self.assertEqual(1,self.push(a)['changed'])
        self.assertEqual(1,self.push(wrong)['conflicts'])
        self.assertEqual(1,self.push(b)['changed'])
        self.assertEqual(1,self.push(c)['conflicts'])
        alias = a.copy()
        alias[1] = 'alias'
        self.assertEqual(0,self.push(alias)['changed'])
        c[1] = a[1]
        self.assertEqual(1,self.push(c)['conflicts'])
        self.assertEqual([[a[0],2,1520000,0]],self.call()['days'])

    def test_simultaneous_pair_cannot_be_counted_in_reverse(self):
        a = item()
        a[8],a[13],a[17],a[21] = a[9],False,200,200
        b = a.copy()
        b[1],b[4],b[23],b[24] = 'alternate',-1,-1,1
        b[15:19], b[19:23] = a[19:23], a[15:19]
        b[6], b[7] = a[7],a[6]
        self.assertEqual(1,self.push(a)['changed'])
        self.assertEqual(1,self.push(b)['conflicts'])
        self.assertEqual([a],self.call()['rows'])

    def test_broker_day_and_erase_with_client_clock_skew(self):
        wrong = item()
        wrong[22] = '2026-12-19'
        self.push(wrong,status=400)
        self.now = chicago('2026-12-18T11:04:59')
        a = item()
        self.assertEqual(1,self.push(a)['changed'])
        self.call('erase')
        self.now += 90
        self.assertEqual(1,self.push(a,generation=1)['expired'])
        self.assertEqual([],self.call()['rows'])

    def test_unknown_direction_signed_values_and_rithmic(self):
        r = item()
        r[6:8] = [-100,0]
        r[8] = r[9]
        r[11:14] = [-100000,2100000,False]
        self.assertEqual(1,self.push(r)['changed'])
        self.assertEqual([r],self.call()['rows'])
        other = item(2)
        other[14] = 'RITHMIC_FIFO'
        other[4] = other[23] = -1
        other[24] = 1
        other[10:13] = [-2000000,100000,-2100000]
        self.push(other,status=400)
        args = dict(channel='RITHMIC',key='b'*64)
        self.assertEqual(1,self.push(other,**args)['changed'])
        self.assertEqual([other],self.call(**args)['rows'])

    def test_atomic_malformed_batch_and_bounds(self):
        for k,bad in ((0,'2026-03-27'),(1,''),(2,{}),(3,'MNQ\nH7'),(5,True),(7,1.3),(8,-1),
                      (9,(NOW+1000)*1000),(12,420),(13,'true'),(14,'UNKNOWN'),(15,'3'),
                      (17,20),(18,20260201),(19,'a'*161),(20,''),(23,False),(24,1)):
            invalid = item()
            invalid[k] = bad
            self.push(item(2),invalid,status=400)
        self.call(after=-1,status=400)
        self.call(v=True,status=400)
        self.call(key='0'*21,status=400)
        self.call(action='erase',generation=False,status=400)
        self.push(*([item()]*49),status=400)
        self.assertEqual([],self.call()['rows'])
        self.assertEqual(0,self.db.execute('SELECT count(*) FROM pc_account').fetchone()[0])

    def test_incremental_paging_and_erase_barrier(self):
        for start in (1,49,97):
            self.push(*(item(i) for i in range(start,start+48)))
        page = self.call()
        self.assertTrue(page['more'])
        self.assertEqual(128,len(page['rows']))
        tail = self.call(after=page['after'])
        self.assertFalse(tail['more'])
        self.assertEqual(16,len(tail['rows']))
        self.assertEqual(144,tail['days'][0][1])
        self.assertEqual(1,self.call('erase')['generation'])
        self.push(item(),status=409)
        self.call('erase',status=409)
        self.assertEqual(1,self.push(item(),generation=1)['expired'])
        self.assertEqual([],self.call(after=144)['rows'])
        self.now = chicago('2027-01-04T13:00:00')
        fresh = item(201,'2027-01-04')
        self.assertEqual(1,self.push(fresh,generation=1)['changed'])
        self.assertEqual([fresh],self.call(after=1,generation=0)['rows'])
        self.assertEqual([fresh],self.call(after=144)['rows'])
        self.assertEqual([],self.call(after=1,generation=1)['rows'])


class AuthenticatedRoute(unittest.TestCase):
    def setUp(self):
        import service
        self.s = service
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        for ctx in (patch.object(service,'db_path',temporary.name+'/accounts.db'),
                    patch.object(service.time,'time',return_value=NOW),
                    patch.dict(service.app.config, TESTING=True)):
            ctx.start()
            self.addCleanup(ctx.stop)
        service.init()
        self.client = service.app.test_client()
        with closing(service.connect()) as db, db:
            for name in ('alice','bob'):
                db.execute('INSERT INTO users VALUES(?,?,?)',(name,'',NOW+3600))
            db.executemany('INSERT INTO sessions VALUES(?,?,?)',[
                (service.digest(device),user,NOW+3600)
                for device,user in (('desk','alice'),('tablet','alice'),('other','bob'))])
            db.execute("INSERT INTO follows VALUES('bob','alice')")
            db.execute("INSERT INTO account_labels VALUES('alice','test','Keep this')")
            self.rev = db.execute('SELECT rev FROM social_revision').fetchone()[0]

    def call(self, device, body, status=200):
        with self.s.app.test_client() as client:
            res = client.post('/ut/v1/pine-social',json=body,headers={'Authorization':'Bearer '+device})
            self.assertEqual(status,res.status_code,res.data)
            self.assertEqual('no-store',res.headers['Cache-Control'])
            return json.loads(res.data) if status==200 else None

    def test_two_devices_and_follower_isolation(self):
        from concurrent.futures import ThreadPoolExecutor
        row = item()
        push = dict(QUERY,action='push',generation=0,rows=[row])
        read = dict(QUERY,action='pull',after=0)
        self.call('missing',read,status=401)
        self.call('desk',dict(push,owner='bob'),status=400)
        self.call('desk',dict(push,note='x'*16384),status=413)
        with ThreadPoolExecutor(max_workers=2) as pool:
            changes = list(pool.map(lambda d:self.call(d,push)['changed'],('tablet','desk')))
        self.assertEqual([0,1],sorted(changes))
        self.s.init()
        self.assertEqual([row],self.call('tablet',read)['rows'])
        self.assertEqual([],self.call('other',read)['rows'])
        self.assertEqual([],self.call('other',dict(op='read',page='rank'))['posts'])
        with closing(self.s.connect()) as db, db:
            self.assertEqual(self.rev,db.execute('SELECT rev FROM social_revision').fetchone()[0])
            self.assertEqual('Keep this',db.execute("SELECT alias FROM account_labels").fetchone()[0])
            for table in ('social_day','community_history','social_notes','social_notifications'):
                self.assertEqual(0,db.execute('SELECT count(*) FROM '+table).fetchone()[0])
        self.call('other',dict(QUERY,action='erase',generation=0))
        self.assertEqual([row],self.call('desk',read)['rows'])
        self.call('desk',dict(QUERY,action='erase',generation=0))
        self.call('tablet',push,status=409)
        self.assertEqual([],self.call('tablet',read)['rows'])

    def test_login_logout_revocation_and_muted(self):
        password = 'temporary-for-test-only'
        with closing(self.s.connect()) as db, db:
            db.execute('UPDATE users SET pw=? WHERE name=?',(self.s.hasher.hash(password),'alice'))
        res = self.client.post('/ut/v1/login',data=dict(name='alice',password=password,platform='windows'))
        self.assertEqual(200,res.status_code)
        token = res.get_data(as_text=True)
        query = dict(QUERY,action='pull',after=0)
        self.call(token,query)
        res = self.client.post('/ut/v1/logout',headers={'Authorization':'Bearer '+token})
        self.assertEqual(200,res.status_code)
        self.call(token,query,status=401)
        with closing(self.s.connect()) as db, db:
            db.execute("INSERT INTO access_state VALUES('alice',0,1)")
            db.execute("INSERT INTO social_muted VALUES('bob')")
        self.call('desk',query,status=401)
        self.call('other',query,status=403)


if __name__ == '__main__':
    unittest.main()
