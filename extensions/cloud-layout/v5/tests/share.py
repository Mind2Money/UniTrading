import sys,tempfile
sys.path.insert(0,'v5')
import service as s
with tempfile.TemporaryDirectory() as d:
 s.db_path=d+'/local'
 s.init()
 c=s.app.test_client()
 def account(name):
    form={'name':name,'password':'test-layout-123'}
    s.invite_many([(name,'temporary-example')])
    assert c.post('/ut/v1/activate',data=dict(form,password='temporary-example',new_password=form['password'])).status_code==200
    return {'Authorization':'Bearer '+c.post('/ut/v1/login',data=form).text}
 a,b=account("alpha"),account("bravo")
 def post(op,user=a,data=b'',status=200):
    r=c.post('/ut/v1/layout-'+op,headers=user,data=data)
    assert r.status_code==status,(op,r.status_code,r.text)
    return r.text
 payload=b'UTL3'+b'A'*80
 r=post('save?name=ES&v=3&caption=ES%2C%205',data=payload)
 path='?name=ES&rev='+r
 assert 'ES, 5' in post('index')
 assert 'ES' not in post('index',b)
 cp=post('copy'+path+'&dest=NEW')
 post('rename'+path+'&dest=NEW',status=409)
 post('rename?name=NEW&rev='+cp+'&dest=NQ')
 code=post('share'+path)
 assert post('import',b,code.encode())==payload.decode()
 post('unshare'+path)
 post('import',b,code.encode(),404)
 code=post('share'+path)
 post('save'+path+'&v=3',data=payload)
 post('import',b,code.encode(),404)
 assert 'NQ' in post('index')
 print('COPY RENAME SHARE IMPORT INVALIDATE OK')
