"""End-to-end community tests. Never uses a real login or a live server."""
import unittest, sys, tempfile, time
from pathlib import Path
from unittest.mock import patch
sys.path.insert(0,str(Path(__file__).resolve().parents[1]))
import service as s
from contextlib import closing

class Social(unittest.TestCase):
    def setUp(self):
        tmp=tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        s.db_path=tmp.name+'/accounts.db'
        s.init()
        s.init()
        self.now=int(time.time())
        self.client=s.app.test_client()
        s.app.testing=True
        self.count=0
        with closing(s.connect()) as db, db:
            for user in ['luna','mike','alex']:
                db.execute('INSERT INTO users VALUES(?,?,?)',(user,'',self.now+86400))
                db.execute('INSERT INTO sessions VALUES(?,?,?)',(s.digest(user),user,self.now+86400))
            db.execute("""INSERT INTO community_pine(owner,title,created,access,source)
                         VALUES('luna','Daily',?,'open','private test content')""",(self.now,))
    def call(self,who='luna',op='read',code=200,**kw):
        self.count+=1
        resp=self.client.post('/ut/v1/pine-social',json=dict(op=op,**kw),headers={'Authorization':'Bearer '+who})
        self.assertEqual(resp.status_code,code,resp.data)
        return s.json.loads(resp.data) if code==200 else None
    def post(self,who='luna',code=200,**kw):
        args=dict(origin='Rithmic',key=s.digest(who),ccy='USD',amount=249000000,asOf=self.now,
                  day='',board='eval',public=True,rank=True,note='test',alias='')
        self.call(who,'publish',code,**dict(args,**kw))
    def test_rithmic_and_tradovate(self):
        self.post()
        self.post('mike',amount=343000000,origin='Tradovate',day=s.social_day(self.now))
        self.post('alex',board='live')
        result=self.call(page='rank')
        self.assertEqual([p['author'] for p in result['posts']],['mike','luna'])
        self.assertEqual([p['place'] for p in result['posts']],[1,2])
        self.assertFalse(any(p['verified'] for p in result['posts']))
        self.assertNotIn(s.digest('luna'),str(result))
        self.assertEqual(self.call(page='rank',board='live')['posts'][0]['author'],'alex')
        self.call('mike','follow',author='luna',on=True)
        self.assertEqual(self.call('mike',page='rank',only=True)['posts'][0]['place'],2)
        self.post(verified=True,code=400)
        self.post('mike',key=s.digest('luna'),code=409)
        self.post(day='2001-01-01',code=422)
        self.post(ccy='CNY',code=400)
        self.post(origin='Demo',board='demo',code=400)
        self.post(amount=-3000,code=400)
        self.post(amount=20.1,code=400)
        self.post(public=False,code=400)
        self.post(asOf=self.now-86401,code=422)
    def test_filters_and_popular_scripts(self):
        self.post()
        self.assertEqual([p['origin'] for p in self.call(filter='pnl')['posts']],['Rithmic'])
        first=self.call(filter='scripts')['posts']
        self.assertEqual([p['title'] for p in first],['Daily'])
        with closing(s.connect()) as db, db:
            db.execute("""INSERT INTO community_pine(owner,title,created,access,source)
                         VALUES('alex','Newest',?,'open','test')""",(self.now+2,))
        self.call('mike','like',item=first[0]['item'],on=True)
        self.assertEqual(self.call(page='scripts')['posts'][0]['title'],'Newest')
        self.assertEqual(self.call(page='scripts',filter='popular')['posts'][0]['title'],'Daily')
        self.call(filter='invalid',code=400)
        self.call(page='rank',filter='pnl')

    def test_privacy_and_withdraw(self):
        self.post(public=False,rank=False)
        mine=self.call()['mine']
        key=mine['item']
        self.assertFalse([p for p in self.call('mike')['posts'] if p['item']==key])
        self.call('mike','comments',404,item=key)
        self.call('mike','follow',author='luna',on=True)
        self.call('mike','comment',item=key,body='hello')
        self.call('mike','like',item=key,on=True)
        self.call('mike','save',item=key,on=True)
        p=self.call('mike',page='saved')['posts'][0]
        self.assertEqual((p['likes'],p['replies']),(1,1))
        self.call('mike','withdraw',id=int(key[1:]))
        self.assertIsNotNone(self.call()['mine'])
        self.call('mike','follow',author='luna',on=False)
        self.assertFalse(self.call('mike',page='saved')['posts'])
        self.post(key='2'*64)
        self.assertEqual(len(self.call(page='rank')['posts']),1)
        self.assertEqual(self.call()['mine']['replies'],0)
        self.call(op='withdraw',id=int(self.call()['mine']['item'][1:]))
        self.assertFalse(self.call()['top'])
        self.assertIsNone(self.call()['mine'])
    def test_search_and_follow(self):
        self.call('invalid',code=401)
        self.call('luna','follow',400,author='luna',on=True)
        self.assertEqual(self.call('alex',page='search',query='Lun')['people'][0]['name'],'luna')
        self.call('alex','follow',author='luna',on=True)
        r=self.call('alex',page='following')
        self.assertEqual(r['posts'][0]['title'],'Daily')
        self.assertNotIn('private test content',str(r))
        self.assertEqual(self.call(page='profile')['profile']['followers'],1)
        self.assertTrue(self.call('alex',page='scripts',only=True)['posts'])
    def test_next_day(self):
        self.post()
        with patch.object(s.time,'time',return_value=self.now+87000):
            with closing(s.connect()) as db, db:
                db.execute("UPDATE sessions SET expiry=expiry+87000")
            self.assertEqual(self.call(page='rank')['posts'],[])
            self.assertIsNone(self.call()['mine'])
if __name__=='__main__': unittest.main()
