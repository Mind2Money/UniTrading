"""HTTP regression with synthetic users, private temporary media, and no external services."""
import os, json, unittest, io, time, sqlite3
from unittest.mock import patch
from contextlib import closing
import social
import community_extra as extra
import community_media as media
from PIL import Image
s=social.s

class PhaseOne(unittest.TestCase):
    def setUp(self):
        env=patch.dict(os.environ,UT_SOCIAL_ADMINS='alex')
        env.start()
        self.addCleanup(env.stop)
        for key in ('UT_MEDIA_DIR','UT_MEDIA_BUCKET','UT_MEDIA_ENDPOINT'):
            os.environ.pop(key,None)
        original=s.db_path
        social.Social.setUp(self)
        self.addCleanup(setattr,s,'db_path',original)
    call=social.Social.call

    def page(self,user='luna',page='home',**kw):
        return self.call(user,page=page,phase=1,limit=20,**kw)
    def file(self,who,body,code=200):
        res=self.client.post('/ut/v1/pine-media',data=body,headers={'Authorization':'Bearer '+who})
        self.assertEqual(res.status_code,code,res.data[:70])
        return res.data
    def upload(self):
        raw=io.BytesIO()
        Image.new('RGB',(2200,1100),'navy').save(raw,'JPEG',comment=b'private info')
        return self.file('luna',raw.getvalue()).decode()
    def note(self,visibility='public',photos=None):
        return self.call(op='post',body='交易计划\n第二行',topics=['MNQ'],photos=photos or [],visibility=visibility)['item']

    def test_notes_permissions_and_images(self):
        image=self.upload()
        req=json.dumps(dict(id=image,size='thumb')).encode()
        self.file('mike',req,404)
        self.file('unknown',req,401)
        self.file('mike',b'no-image',400)
        self.call('mike','post',400,body='x',visibility='public',photos=[image])
        self.call(op='post',code=400,body='x',visibility='public',photos=[image])
        key=self.note('followers')
        # Existing photo posts keep their original access checks after an upgrade.
        with closing(s.connect()) as db, db:
            db.execute("UPDATE social_media SET post=?,position=0 WHERE id=?",(int(key[1:]),image))
        self.assertFalse(any(p['item']==key for p in self.call()['posts']))
        self.assertFalse(self.page('mike',filter='notes')['posts'])
        self.file('mike',req,404)
        self.call('mike','follow',author='luna',on=True)
        self.assertEqual(self.page('mike',filter='photos')['posts'][0]['photos'],[image])
        self.assertEqual(self.page('mike',query='MNQ')['posts'][0]['body'],'交易计划\n第二行')
        thumb=self.file('mike',req)
        self.assertNotIn(b'private info',thumb)
        self.assertEqual(Image.open(io.BytesIO(thumb)).width,640)
        full=self.file('mike',req.replace(b'thumb',b'full'))
        self.assertEqual(Image.open(io.BytesIO(full)).width,2048)
        self.call(op='visibility',item=key,visibility='self')
        self.file('mike',req,404)
        self.call('mike','like',404,item=key,on=True)
        self.call('mike','remove',404,item=key)
        self.call(op='pin',item=key,on=True)
        self.assertTrue(self.page(page='profile')['posts'][0]['pinned'])
        self.call(op='remove',item=key)
        self.file('luna',req,404)
        with closing(s.connect()) as db, db:
            media.cleanup(db,s.db_path,int(time.time())+86401)
            self.assertEqual(db.execute('SELECT count(*) FROM social_media').fetchone()[0],0)

    def test_profile_and_messaging(self):
        av=self.upload()
        self.call(op='profile',nick='计划派',symbols='MCL',avatar=av)
        self.assertEqual(self.page(page='profile')['profiles']['luna']['avatar'],av)
        key=self.note()
        self.call('mike','follow',author='luna',on=True)
        for _ in range(2): self.call('mike','like',item=key,on=True)
        self.call('mike','comment',item=key,body='hi')
        self.call('mike','save',item=key,on=True)
        self.assertEqual(self.page('mike','saved')['posts'][0]['item'],key)
        self.assertEqual(self.call(op='unread')['unread'],3)
        messages=self.page(page='inbox')['messages']
        self.assertEqual([m['kind'] for m in messages],['comment','like','follow'])
        self.call('mike','seen',id=messages[0]['id'])
        self.assertEqual(self.call(op='unread')['unread'],3)
        self.call(op='seen',id=0)
        self.call(op='silence',kind='comment',on=True)
        self.call('mike','comment',item=key,body='ok')
        self.assertEqual(self.call(op='unread')['unread'],0)
        self.call('mike','watch',topic='MNQ',on=True)
        self.assertIn('MNQ',self.page('mike',filter='recommended')['topics'])
        self.call('mike','block',author='luna',on=True)
        self.assertEqual(self.page('mike','blocked')['blocked'],['luna'])
        self.assertFalse(self.page('mike','saved')['posts'])
        self.call('mike','comments',404,item=key)
        self.call('mike','block',author='luna',on=False)
        self.assertTrue(self.page('mike','item',query=key)['posts'])
        self.call('mike','hide',item=key,on=True)
        self.assertFalse(self.page('mike','item',query=key)['posts'])
        self.call('mike','hide',item=key,on=False)
        self.assertEqual(self.page('mike','item',query=key)['posts'][0]['views'],0)

    def test_reports_require_server_role(self):
        key=self.note()
        self.call('mike','report',item=key,reason='spam')
        self.call('mike','read',403,page='admin',phase=1)
        r=self.page('alex','admin')['reports'][0]
        self.call('mike','moderate',403,id=r['id'],decision='remove')
        self.call('alex','moderate',id=r['id'],decision='remove')
        self.assertFalse(self.page('mike',filter='notes')['posts'])
        self.assertEqual(self.page('alex','admin',filter='handled')['reports'][0]['decision'],'remove')
        self.call('mike','comments',404,item=key)

    def test_self_media_and_disabled_users(self):
        key=self.note('self')
        self.assertFalse(self.page('alex','item',query=key)['posts'])
        self.call('alex','comment',404,item=key,body='hello')
        with closing(s.connect()) as db,db:
            db.execute("INSERT INTO access_state VALUES('luna',0,1)")
        self.call('luna','unread',401)

if __name__=='__main__':unittest.main()
