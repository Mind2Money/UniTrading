"""Integration checks with temporary databases, local media and synthetic users only."""
import json
import unittest
from contextlib import closing
from datetime import date, timedelta
import community_phase1 as base
import social
import community_studio as studio

s=social.s


class Studio(unittest.TestCase):
    setUp=base.PhaseOne.setUp
    call=social.Social.call
    post=social.Social.post
    file=base.PhaseOne.file
    upload=base.PhaseOne.upload

    def page(self,who='luna',**kwargs):
        return self.call(who,phase=1,studio=True,limit=20,**kwargs)

    def note(self,who='luna',visibility='public',**options):
        return self.call(who,'post',visibility=visibility,**dict(dict(body='plan',topics=['MNQ']),**options))['item']

    def chart(self):
        return dict(kind='chart',symbol='@MNQ',seconds=60,at=self.now,bars=[300,800,50,400]*80,
                    lines=[[100,200,300,400]],studies=[[-1,400]*40],markers=[100,50,1])

    def review(self):
        return dict(kind='review',symbol='MES',seconds=60,at=self.now,start=self.now-180,
                    strategy='回踩',side='多单')

    def packet(self,kind='SINGLE',**overrides):
        import io
        from PIL import Image
        def jpeg(shape):
            raw=io.BytesIO()
            Image.new('RGB',shape,'white').save(raw,'JPEG')
            return raw.getvalue()
        full,thumb=jpeg((1692,900)),jpeg((752,400))
        card=self.review()
        del card['strategy']
        if kind=='MULTI':card.update(side='多笔复盘')
        if kind=='DAY':card.update(symbol='DAY',seconds=86400,side='每日战报')
        info=dict(version=1,source='Tradovate',board='eval',count=1 if kind=='SINGLE' else 3,
                  day=s.social_day(self.now),kind=kind,card=card,bytes=len(full))
        return b'UTR1\n'+json.dumps(dict(info,**overrides)).encode()+b'\n'+full+thumb,card,full,thumb

    def test_report_attachment(self):
        self.assertEqual(self.page()['tradeImages'],1)
        for kind in ['SINGLE','MULTI','DAY']:
            raw,card,full,thumb=self.packet(kind)
            image=self.file('luna',raw).decode()
            args=dict(photos=[image],visibility='followers',card=card)
            self.call('alex','post',400,**args)
            self.call(op='post',code=400,**dict(args,card=dict(card,symbol='FAKE')))
            self.call(op='profile',code=400,avatar=image)
            key=self.note(**args)
            self.call(op='post',code=400,**args)
            self.call(op='edit',code=400,item=key,body='change',**dict(args,photos=[]))
            self.call(op='edit',item=key,body='keep',**args)
            for size,expected in [('full',full),('thumb',thumb)]:
                req=json.dumps(dict(id=image,size=size)).encode()
                self.file('alex',req,404)
                self.assertEqual(self.file('luna',req),expected)
            self.call(op='remove',item=key)
            self.file('luna',req,404)

    def test_rejected_uploads(self):
        for bad in (dict(source='Demo'),dict(board='demo'),dict(count=2),dict(user='abc'),dict(day='2000-01-01'),
                    dict(count=True),dict(card=self.chart()),dict(bytes=-1),dict(card=dict(self.review(),prices='x'))):
            self.file('luna',self.packet(**bad)[0],400)
        raw,card,full,thumb=self.packet()
        for bad in [raw[:-1],raw+b'xx',raw.replace(thumb,full),raw.replace(b'JFIF',b'Exif'),b'UTR1\n{}\n']:
            self.file('luna',bad,400)
        image=self.upload()
        self.call(op='post',code=400,visibility='public',card=card,photos=[image])
        self.call(op='post',code=400,visibility='public',card=card)
        self.call(op='post',code=400,visibility='public',card={},photos=[image])
        self.call(op='edit',code=400,item=self.note(),visibility='public',card={},photos=[image])
        image=self.file('luna',raw).decode()
        with closing(s.connect()) as db,db:
            db.execute("UPDATE social_media SET created=created-90000 WHERE id=?",(image,))
        self.call(op='post',code=400,visibility='public',card=card,photos=[image])
        import community_media
        with closing(s.connect()) as db,db:
            community_media.cleanup(db,s.db_path,self.now)
            self.assertFalse(db.execute('SELECT * FROM trade_images').fetchall())

    def test_new_db_and_note_privacy(self):
        self.call(op='post',code=400,visibility='public',card=self.chart())
        # Simulate the pre-upgrade row without allowing new standalone chart submissions.
        first=self.note()
        with closing(s.connect()) as db, db:
            db.execute("INSERT INTO note_details VALUES(?,?,?,?,?,?)",
                       (int(first[1:]),'chart','MNQ',json.dumps(self.chart()),'',0))
        second=self.note('alex',quote=first)
        self.assertEqual(self.page('alex',page='item',query=second)['posts'][0]['quote'],first)
        self.assertEqual(self.page(filter='charts',symbol='MNQ')['posts'][0]['card'],self.chart())
        self.call('alex','edit',403,item=first,visibility='public',body='x')
        self.call(op='edit',item=first,visibility='self',card=self.chart(),body='revised')
        self.assertTrue(self.page(page='item',query=first)['posts'][0]['edited'])
        self.assertFalse(self.page('mike',page='item',query=second)['posts'][0]['quote'])
        self.assertFalse(self.page('alex',filter='charts')['posts'])
        self.assertFalse(self.page('alex',page='item',query=first)['posts'])
        self.call('mike','post',400,body='quote',quote=first,visibility='public')
        self.call(op='post',code=400,body='x',card=dict(self.chart(),accountId='secret'),visibility='public')
        for bad in (dict(bars=[1,2]),dict(studies=[[30]]),dict(bars=[1,2,3,1001]),dict(lines='path'),dict(markers=[1,1,2])):
            self.call(op='post',code=400,card=dict(self.chart(),**bad),visibility='public')
        self.call(op='post',code=400,card=dict(self.review(),start=self.now+1),visibility='public')

    def test_empty_body_review_and_filters(self):
        raw=self.packet()[0]
        key=self.note(body='',card=self.review(),topics=['MES'],photos=[self.file('luna',raw).decode()])
        self.note('alex',card=self.review(),visibility='self',photos=[self.file('alex',raw).decode()])
        for k in (dict(page='profile',author='luna',filter='journal'),dict(filter='reviews',symbol='MES'),
                  dict(page='rank',period='reviews'),dict(page='search',query='回踩')):
            self.assertEqual([p['item'] for p in self.page(**k)['posts']],[key])
        self.assertEqual(self.page('alex',page='rank',period='reviews')['posts'][0]['item'],key)
        self.assertEqual(self.page('mike',filter='journal')['posts'],[])
        self.assertEqual(self.page('mike',filter='reviews',symbol='ES')['posts'],[])
        self.assertIn('MES',self.page('mike')['hot'])
        self.assertFalse(self.page('mike',page='rank')['posts'])
        self.assertNotIn('account_key',str(self.page()))

    def test_conversation_and_media(self):
        key=self.note()
        photo=self.upload()
        raw=json.dumps(dict(id=photo,size='thumb')).encode()
        def talk(who='luna',op='comments',code=200,**kw):
            return self.call(who,op,code,item=key,studio=True,**kw)
        parent=talk('mike','comment',body='@alex Test')['comments'][0]['id']
        self.assertTrue(self.page('alex',page='inbox')['messages'])
        talk(op='comment',code=400,parent=parent,photo=photo,body='reply')
        self.call(op='comment',code=400,item=key,body='legacy',photo=photo)
        answer=talk(op='comment',parent=parent,body='reply')['comments'][0]
        # Retain access to an old photo reply.
        with closing(s.connect()) as db,db:
            db.execute("UPDATE reply_info SET photo=? WHERE id=?",(photo,answer['id']))
            db.execute("UPDATE social_media SET slot='reply' WHERE id=?",(photo,))
        self.assertEqual(answer['target'],'mike')
        self.file('mike',raw)
        talk('alex','pinReply',403,id=parent,on=True)
        talk('alex','react',id=parent,on=True)
        self.assertEqual(talk('alex','react',id=parent,on=True,hot=True)['comments'][0]['likes'],1)
        self.assertTrue(talk(op='pinReply',id=parent,on=True)['comments'][0]['pinned'])
        another=self.note()
        self.call('alex','comment',400,item=another,parent=parent,body='wrong post',studio=True)
        for j in range(21):talk('mike','comment',body=str(j))
        self.assertTrue(talk()['more'])
        self.assertEqual(len(talk(offset=20)['comments']),3)
        self.call(op='visibility',item=key,visibility='self')
        self.file('mike',raw,404)
        talk('alex','comments',404)
        self.call(op='remove',item=key)
        self.file('luna',raw,404)
        with closing(s.connect()) as db:
            self.assertEqual(db.execute('SELECT count(*) FROM reply_info').fetchone()[0],0)

    def test_indicators_and_unique_versions(self):
        photo=self.upload()
        raw=json.dumps(dict(id=photo,size='thumb')).encode()
        with closing(s.connect()) as db, db:
            for owner,name in [('luna','Daily v2'),('alex','Daily')]:
                db.execute("INSERT INTO community_pine(owner,title,created,access,source) VALUES(?,?,?,'open','test')",
                           (owner,name,self.now))
        self.call(op='scriptInfo',item='s1',description='source-free description',cover=photo,symbols='ES, MNQ',version='1.0')
        self.file('alex',raw)
        self.call(op='scriptInfo',item='s2',previous='s1',version='2.0')
        self.call('alex','scriptInfo',400,item='s3',previous='s1')
        self.call('alex','scriptInfo',403,item='s2')
        self.call('luna','rate',403,item='s1',score=5)
        self.call('mike','rate',400,item='s1',score=6)
        for score in (1,5):
            self.call('mike','rate',item='s1',score=score)
            self.call('mike','used',item='s1')
        self.call('alex','save',item='s1',on=True)
        info=self.page(page='scripts',filter='rated')['posts'][0]['indicator']
        self.assertEqual([info[k] for k in ('votes','rating','users','saves','next')],[1,5,1,1,'s2'])
        self.assertEqual(len(self.page(page='scripts',symbol='MNQ')['posts']),1)
        self.assertEqual(self.page(page='scripts',filter='creator')['stats']['scripts'],2)
        self.assertEqual(self.page(page='search',query='description')['posts'][0]['item'],'s1')
        data=self.client.post('/ut/v1/pine-index',json=dict(protocol=2,id=1),headers={'Authorization':'Bearer mike'})
        self.assertEqual([r['id'] for r in json.loads(data.data)['items']],[1])
        with closing(s.connect()) as db,db:db.execute("DELETE FROM community_pine WHERE id=1")
        self.file('alex',raw,404)

    def test_access_request_is_not_a_grant(self):
        with closing(s.connect()) as db,db:
            db.execute("""INSERT INTO community_pine(owner,title,created,access,sealed,wrapped)
                VALUES('luna','Private',?,'invite',X'01',X'01')""",(self.now,))
        for _ in range(2):self.call('mike','requestAccess',item='s2')
        def item(who):
            return self.page(who,page='item',query='s2')['posts'][0]
        self.assertFalse(item('mike')['allowed'])
        self.assertEqual(item('luna')['indicator']['applicants'],['mike'])
        self.assertNotIn('applicants',item('alex')['indicator'])
        self.call('mike','used',403,item='s2')
        self.call('mike','rate',403,item='s2',score=4)
        self.call('alex','decline',403,item='s2',author='mike')
        self.call(op='decline',item='s2',author='mike')
        self.assertFalse(item('mike')['indicator']['requested'])
        self.call('mike','requestAccess',item='s2')
        with closing(s.connect()) as db,db:db.execute("INSERT INTO pine_members VALUES(2,'mike',0)")
        self.assertTrue(item('mike')['allowed'])
        self.assertEqual(item('luna')['indicator']['applicants'],[])

    def test_history_explicit_consent_and_withdrawal(self):
        def board(group='eval'):
            return self.page('mike',page='rank',period='week',board=group)['stats']['rows']
        self.post()
        self.assertFalse(board())
        self.post(code=400,public=False,history=True,rank=False)
        self.post(code=400,origin='Demo',board='demo',history=True,rank=False)
        self.post(history=True,amount=-300,rank=False)
        self.assertEqual(board()[0]['curve'],[-300])
        self.post(history=True,amount=400)
        self.assertEqual(board()[0]['curve'],[400])
        self.assertFalse(board('live'))
        self.post('alex',board='live',history=True)
        self.assertEqual(board('live')[0]['author'],'alex')
        self.post(history=False,rank=False)
        self.assertFalse(board())
        self.post(history=True)
        key=self.page()['mine']['item']
        self.call('alex','withdraw',id=int(key[1:]))
        self.assertEqual(len(board()),1)
        self.call(op='withdraw',id=int(key[1:]))
        self.assertFalse(board())
        self.post(history=True)
        self.call(op='forgetStats')
        self.assertFalse(board())
        self.assertIsNotNone(self.page()['mine'])

    def test_streak_missing_days_rank_and_separate_accounts(self):
        start,end=studio.interval(s.social_day(self.now),'month',1)
        with closing(s.connect()) as db,db:
            monday=date.fromisoformat(start)
            monday+=timedelta(days=(-monday.weekday())%7)
            for i,n in [(0,100),(1,50),(3,50),(4,50),(7,50),(8,-150),(9,500)]:
                db.execute('INSERT INTO community_history VALUES(?,?,?,?,?)',
                           ((monday+timedelta(days=i)).isoformat(),'luna','k1' if i!=9 else 'k2','eval',n))
        def results(period):
            return self.page('mike',page='rank',period=period,ago=1)['stats']['rows']
        self.assertEqual(len(results('month')),2)
        best=results('streak')[0]
        self.assertEqual(best['days'],6)
        self.assertEqual(best['streak'],3)
        self.assertEqual(best['drawdown'],150)
        self.assertEqual(best['curve'],[100,150,200,250,300,150])
        self.assertEqual(len(results('stable')),1)
        self.assertNotIn('k1',json.dumps(best))
        self.call('mike','block',author='luna',on=True)
        self.assertFalse(results('month'))

    def test_recommendations_and_lazy_pages(self):
        self.call('alex','follow',author='luna',on=True)
        for n in range(24):self.note('mike',body='other '+str(n))
        key=self.note()
        self.call('mike','save',item=key,on=True)
        first=self.page('alex',filter='recommended')
        self.assertEqual(first['posts'][0]['item'],key)
        self.assertEqual(self.page(filter='popular')['posts'][0]['item'],key)
        second=self.page('alex',filter='recommended',offset=20)
        self.assertTrue(first['more'])
        self.assertFalse(second['more'])
        self.assertFalse({p['item'] for p in first['posts']} & {p['item'] for p in second['posts']})
        self.assertNotIn('studio',self.call('alex',phase=1))


class EmptyServer(unittest.TestCase):
    def test_fresh_install_activate_publish_and_restart(self):
        import tempfile
        with tempfile.TemporaryDirectory() as root:
            self.addCleanup(setattr,s,'db_path',s.db_path)
            s.db_path=root+'/accounts.db'
            s.init()
            with closing(s.connect()) as db:
                for table in ('users','community_history','social_notes','indicator_info','social_comments'):
                    self.assertEqual(db.execute('SELECT count(*) FROM '+table).fetchone()[0],0)
            s.invite_many([('fresh_test','local-test-only')])
            client=s.app.test_client()
            self.assertEqual(client.post('/ut/v1/activate',data=dict(name='fresh_test',
                password='local-test-only',new_password='local-after-activation',platform='windows')).status_code,200)
            auth=client.post('/ut/v1/login',data=dict(name='fresh_test',password='local-after-activation',platform='windows'))
            self.assertEqual(auth.status_code,200)
            headers={'Authorization':'Bearer '+auth.text}
            def request(**body):
                response=client.post('/ut/v1/pine-social',json=body,headers=headers)
                self.assertEqual(response.status_code,200)
                return json.loads(response.data)
            first=request(op='read',phase=1,studio=True,limit=20)
            self.assertTrue(first['studio'])
            self.assertEqual(first['posts'],[])
            item=request(op='post',body='first',card={},visibility='self')['item']
            s.init()
            self.assertEqual(request(op='read',phase=1,studio=True)['posts'][0]['item'],item)
            with closing(s.connect()) as db:
                self.assertEqual(db.execute('PRAGMA integrity_check').fetchone()[0],'ok')


if __name__=='__main__':
    unittest.main()
