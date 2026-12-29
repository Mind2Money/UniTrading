"""Exercise the real feed against synthetic accounts, with no network or production database."""
from pathlib import Path
import json
import sys
import tempfile
import time
import unittest
from contextlib import closing
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import service as s


class SocialLoad(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.addCleanup(setattr, s, 'db_path', s.db_path)
        s.db_path = tmp.name + '/load.db'
        s.init()
        self.client = s.app.test_client()
        self.now = now = int(time.time())
        day = s.social_day(now)
        def name(i):
            return 'mock%04d' % (i % 1000)
        with closing(s.connect()) as db, db:
            db.executemany("INSERT INTO users VALUES(?,?,?)",
                [(name(i),'',now+86400) for i in range(1000)])
            db.executemany("INSERT INTO sessions VALUES(?,?,?)",
                [(s.digest(name(i)),name(i),now+86400) for i in range(1000)])
            db.executemany("INSERT INTO community_pine(owner,title,access,source,created) VALUES(?,?,'open','test',?)",
                [(name(i),'测试脚本'+str(i),now-3000-i) for i in range(50)])
            db.executemany("""INSERT INTO social_day(day,author,origin,account_key,board,amount,ccy,snapshot,
                reported_day,alias,note,public,ranking,updated) VALUES(?,?,'Rithmic',?,'eval',?,'USD',?,?,
                '模拟考核','早盘结束，按计划执行。',1,1,?)""",
                [(day,name(i),str(i),1000000*(i+1),now-i,day,now-i) for i in range(100)])
            db.executemany("INSERT INTO follows VALUES(?,?)",
                [(name(i),name(i+j+1)) for i in range(1000) for j in range(10)])
            db.executemany("INSERT INTO social_comments(item,who,body,created) VALUES(?,?,'样例',?)",
                [('d'+str(i+1),name(j),now) for i in range(100) for j in range(5)])
            db.executemany("INSERT INTO social_marks VALUES(?,?,'like')",
                [('d'+str(i+1),name(j)) for i in range(100) for j in range(20)])

    def read(self, who='mock0000', **args):
        response = self.client.post('/ut/v1/pine-social', json={'op':'read',**args},
            headers={'Authorization':'Bearer '+who})
        self.assertEqual(response.status_code,200,response.data)
        return json.loads(response.data)

    def test_query_budget(self):
        for page in ('home','rank'):
            counts = []
            for limit in (30,20):
                with closing(s.connect()) as db, db, s.app.test_request_context(json={'op':'read','page':page,'limit':limit,'phase':1 if limit==20 else 0}):
                    seen=[]
                    db.set_trace_callback(seen.append)
                    result=s.community_social(db,self.now,'mock0000')
                    total=sum(q.lstrip().startswith('SELECT') for q in seen)
                    print(page,limit,len(result.data),'bytes',total,'SELECTs')
                    counts.append(total)
                    self.assertLessEqual(total,22)
                    self.assertEqual(len(json.loads(result.data)['posts']),limit)
            self.assertLessEqual(abs(counts[1]-counts[0]),7)

    def test_studio_reads_batch_cards(self):
        with closing(s.connect()) as db, db:
            db.executemany("INSERT INTO social_notes(author,body,topics,visibility,created) VALUES(?,'plan','MES','public',?)",
                           [('mock0000',self.now+1) for _ in range(30)])
            db.execute("""INSERT INTO note_details SELECT id,'note','','{}','s1',0 FROM social_notes""")
            for page in ('scripts','home'):
                seen=[]
                with s.app.test_request_context(json={'op':'read','page':page,'limit':20,'phase':1,'studio':True}):
                    db.set_trace_callback(seen.append)
                    result=json.loads(s.community_social(db,self.now,'mock0000').data)
                    db.set_trace_callback(None)
                count=sum(sql.lstrip().startswith('SELECT') for sql in seen)
                print('studio',page,len(result['posts']),'cards',count,'SELECTs')
                self.assertLessEqual(count,25)
                self.assertEqual(len(result['posts']),20)
                if page=='home':self.assertEqual(result['posts'][0]['quote'],'s1')
                else:self.assertIn('indicator',result['posts'][0])

    def test_read_transaction_and_paging(self):
        events=[]
        connect=s.connect
        def traced():
            db=connect()
            db.set_trace_callback(events.append)
            return db
        with patch.object(s,'connect',traced):
            first=self.read(limit=20)
        self.assertIn('BEGIN',events)
        self.assertNotIn('BEGIN IMMEDIATE',events)
        self.assertFalse(any(q.startswith(('UPDATE','DELETE','INSERT')) for q in events[events.index('BEGIN'):]))
        self.assertEqual(len(self.read()['posts']),30)
        self.assertTrue(first['more'])
        second=self.read(offset=20,limit=20)
        self.assertFalse({r['item'] for r in first['posts']} & {r['item'] for r in second['posts']})
        self.assertEqual(len(self.read(page='following',filter='people')['people']),10)
        self.assertEqual(self.read(page='rank',only=True)['posts'][0]['place'],90)

    def test_cache_is_public_only_and_revision_is_transactional(self):
        self.assertTrue(self.read(page='rank')['posts'][0]['liked'])
        other=self.read('mock0200',page='rank')['posts'][0]
        self.assertFalse(other['liked'])
        self.assertEqual((other['likes'],other['replies']),(20,5))
        with closing(s.connect()) as db, db:
            db.execute("UPDATE social_day SET public=0,ranking=0 WHERE author='mock0099'")
            db.execute("INSERT INTO access_state VALUES('mock0098',0,1)")
        page=self.read(page='rank')
        self.assertEqual(page['posts'][0]['author'],'mock0097')
        self.assertEqual(page['top'][0]['author'],'mock0097')
        self.assertEqual(self.read(board='live')['top'],[])


if __name__=='__main__':
    unittest.main()
