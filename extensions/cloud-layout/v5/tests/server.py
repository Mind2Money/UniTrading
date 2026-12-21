import tempfile,sys
sys.path.insert(0,'v5')
import service as s
with tempfile.TemporaryDirectory() as d:
 s.db_path=d+'/account.db'
 s.init()
 c=s.app.test_client()
 acc={'name':'layout1','password':'test-long-string'}
 assert c.post('/ut/v1/register',data=acc).status_code==403
 s.invite_many([(acc['name'],'temporary-example')])
 assert c.post('/ut/v1/activate',data=dict(acc,password='temporary-example',new_password=acc['password'])).status_code==200
 def login():
    return {'Authorization':'Bearer '+c.post('/ut/v1/login?remember=1',data=acc).text}
 a,b=login(),login()
 s.time.time=lambda:2000000000
 path='/ut/v1/layout-save?name=ES&v=3&rev='
 data=b'UTL3'+b'x'*100
 rev=c.post(path,headers=a,data=data).text
 assert len(rev)==24 and rev in c.post('/ut/v1/layout-list',headers=b).text
 assert c.post(path+rev,headers=a,data=data).status_code==200
 assert c.post(path+rev,headers=b,data=data).status_code==409
 assert c.post('/ut/v1/logout',headers=a).status_code==200
 assert c.post('/ut/v1/layout-list',headers=a).status_code==401
 assert c.post('/ut/v1/layout-list',headers=b).status_code==200
 print("auto login / A-B revision / logout OK")
