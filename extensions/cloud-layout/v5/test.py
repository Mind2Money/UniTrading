import tempfile,time,service as s
with tempfile.TemporaryDirectory() as d:
    s.db_path=d+'/test.db'
    s.init()
    c=s.app.test_client()
    user=dict(name='Alice',password='example-long-test')
    def post(op,code,data=user,token=''):
        r=c.post(s.prefix+op,data=data,headers={'Authorization':'Bearer '+token})
        assert r.status_code==code,(op,r.status_code,r.data)
        return r.get_data(as_text=True)
    post('register',403,dict(name='a'))
    post('register',403)
    s.invite_many([('alice','temporary-example')])
    post('activate',200,dict(user,password='temporary-example',new_password=user['password']))
    post('login',401,dict(user,password='incorrect-test'))
    t=post('login',200)
    post('check',403,token=t)
    s.manage(['grant','alice','30'])
    end=int(post('check',200,token=t))
    s.manage(['grant','Alice','1'])
    assert int(post('check',200,token=t))==end+86400
    post('logout',200,token=t)
    post('check',401,token=t)
    t=post('login',200)
    s.manage(['revoke','alice'])
    post('check',401,token=t)
    t=post('login',200)
    with s.connect() as db:
        db.execute('update users set until=?',(int(time.time())-1,))
    post('check',403,token=t)
    with s.connect() as db:
        db.execute('update sessions set expiry=1')
    post('check',401,token=t)
    for i in range(5):post('check',401)
    post('check',429)
    print('OK')
