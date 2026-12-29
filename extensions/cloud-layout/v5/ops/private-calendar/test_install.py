"""Run in disposable local fixtures, never against a live systemd unit or service."""
import ast
from contextlib import closing, ExitStack
import importlib.util
import json
import os
from pathlib import Path
import re
import sqlite3
import sys
import tempfile
from types import ModuleType
import unittest
from unittest.mock import patch
from zipfile import ZipFile

import install as u
from private_calendar_prune import run as expire

HERE = Path(__file__).resolve().parent
V5 = HERE.parents[1]
sys.path.insert(0, str(V5))
import private_calendar as calendar


def fixture(raw):
    names = {'social_schema', 'pine_schema', 'connect', 'init', 'device', 'community_social', 'social_day'}
    parts = [x for x in ast.parse(raw).body if isinstance(x,ast.FunctionDef) and x.name in names]
    from datetime import datetime
    ns = dict(closing=closing, sqlite3=sqlite3, db_path=str(u.DB), re=re, json=json, datetime=datetime,
              reply=lambda data, status=200:(data,status))
    exec(compile(ast.Module(body=parts,type_ignores=[]), '<service-fixture>','exec'), ns)
    return ns


class InstallTests(unittest.TestCase):
    hub = False

    def setUp(self):
        stack = ExitStack()
        self.addCleanup(stack.close)
        root = Path(stack.enter_context(tempfile.TemporaryDirectory()))
        for key in ('DB','ROOT','APP','SYSTEMD'):
            value = root / str(getattr(u,key)).lstrip('/')
            stack.enter_context(patch.object(u, key, value))
            (value.parent if key=='DB' else value).mkdir(parents=True)
        files = {n:(HERE/n).read_bytes() for n in (u.CLEANER,u.JOB,u.TIMER)}
        files[u.MODULE]=(V5/u.MODULE).read_bytes()
        self.files=files
        if self.hub:
            with ZipFile(os.environ['HUB4_SAMPLE']) as z:
                for name in (u.ENTRY,*u.DEPENDENCIES[:3]):
                    (u.APP/name).write_bytes(z.read('community-studio/'+name))
            hub = ModuleType('community_hub')
            hub.schema=lambda db:db.execute('CREATE TABLE IF NOT EXISTS hub_requests(script,applicant,state,stamp)')
            hub.call=lambda *args:('hub',200)
            stack.enter_context(patch.dict(sys.modules,{'community_hub':hub}))
            (u.APP/'community_hub.py').write_bytes(b'# preserved local plugin\n')
        else:
            original=(V5/u.ENTRY).read_bytes().replace(u.ROUTE.encode(),b'').replace(u.SCHEMA.encode(),b'')
            (u.APP/u.ENTRY).write_bytes(original)
            for name in u.DEPENDENCIES[:3]:
                (u.APP/name).write_bytes((V5/name).read_bytes())
        self.before = u.inventory()
        self.assertNotIn(b'private_calendar', self.before[u.ENTRY])
        api = fixture(self.before[u.ENTRY])
        api['init']()
        self.media = Path(str(u.DB)+'.media')
        self.media.mkdir()
        (self.media/'photo.jpg').write_bytes(b'old media')
        with closing(u.open_db(u.DB,'rw')) as db, db:
            db.execute("INSERT INTO users VALUES('alicia','old-password',1800000000)")
            db.execute("INSERT INTO sessions VALUES('existing-sid','alicia',1800000000)")
            db.execute("INSERT INTO layouts VALUES('alicia','old layout','001',100,X'102040')")
            db.execute("INSERT INTO social_media VALUES('photo','alicia',10,1,'avatar',1)")
            db.execute("INSERT INTO social_notes(author,body,topics,created,visibility) VALUES('alicia','old post','',7,'public')")
            db.execute("INSERT INTO community_history VALUES('2026-10-06','alicia','x','eval',50)")
            if self.hub:
                db.execute("INSERT INTO hub_requests VALUES(1,'alicia','approved',10)")
            self.orig = self.contents(db)
        self.inode=u.DB.stat().st_ino
        self.units={u.SERVICE}
        self.enables=set()
        self.calls=[]
        def ctrl(action,*args,**kw):
            self.calls.append((action,*args))
            unit=args[-1] if args else ''
            if action=='is-active':return 'active' if unit in self.units else 'inactive'
            if action=='is-enabled':return 'enabled' if unit in self.enables else 'disabled'
            if action=='enable':self.enables.add(unit)
            if action=='disable':self.enables.discard(unit);self.units.discard(unit)
            if action=='start':self.units.add(unit)
            if action=='stop':self.units.discard(unit)
            return ''
        stack.enter_context(patch.object(u,'ctl',ctrl))
        stack.enter_context(patch.object(u,'live_check',lambda:None))
        stack.enter_context(patch.object(u,'health',lambda n:None))

    def contents(self,db):
        return {n: db.execute('SELECT * FROM "' + n + '"').fetchall()
                for n in u.tables(db) if not n.startswith('pc_')}

    def preserved(self):
        self.assertEqual(u.DB.stat().st_ino, self.inode)
        with closing(u.open_db(u.DB)) as db:
            self.assertEqual(self.contents(db), self.orig)
        for dep in u.DEPENDENCIES:
            self.assertEqual(u.read(u.dest(dep)), self.before[dep])
        self.assertEqual((self.media/'photo.jpg').read_bytes(), b'old media')
        self.assertIn(u.SERVICE,self.units)

    def test_upgrade_redeploy_and_manual_rollback(self):
        u.check(self.files,calendar)
        self.assertEqual(self.units, {u.SERVICE})
        with closing(u.open_db(u.DB)) as db:
            self.assertNotIn('pc_close',u.tables(db))
        u.maintenance(self.files,calendar)
        self.preserved()
        self.assertIn(u.TIMER,self.units & self.enables)
        after=u.inventory()
        self.assertEqual(after[u.ENTRY].replace(u.SCHEMA.encode(),b'').replace(u.ROUTE.encode(),b''),
                         self.before[u.ENTRY])
        if not self.hub:
            self.assertEqual(after[u.ENTRY],(V5/u.ENTRY).read_bytes())
        call=fixture(after[u.ENTRY])['community_social']
        with closing(u.open_db(u.DB,'rw')) as db, db:
            if self.hub:
                self.assertEqual(call(db,1798351200,'alicia',dict(op='hub-read')),('hub',200))
            msg=dict(op='privateCalendar',v=1,key='a'*64,channel='TDV',ccy='USD')
            for i,day in enumerate(('2026-11-18','2026-12-18')):
                stamp = 1797613200000 - (1-i) * 30 * 86400000
                row=[day,'close-'+str(i),'','MNQH7',1,100,2100000,2100100,stamp,stamp+300000,2000000,
                     1240000,760000,True,'TDV_PAIR',str(i+11),'101',100,day,str(i+91),'191',100,day,1,-1]
                body,status=call(db,1798351200,'alicia',dict(msg, action='push', generation=0, rows=[row]))
                self.assertEqual(status,200,body)
                self.assertEqual(json.loads(body)['changed'],1)
            self.assertEqual(db.execute('SELECT count(*) FROM pc_close').fetchone(),(2,))
        stops=self.calls.count(('stop',u.SERVICE))
        u.maintenance(self.files,calendar)
        self.assertEqual(self.calls.count(('stop',u.SERVICE)), stops)
        self.assertEqual(expire(u.DB,calendar,1798783200,batch=1),1)
        with closing(u.open_db(u.DB,'rw')) as db,db:
            body,status=call(db,1798783200,'alicia',dict(msg,action='pull',after=0))
            self.assertEqual(status,200)
            self.assertEqual([r[0] for r in json.loads(body)['rows']], ['2026-12-18'])
        self.preserved()
        backup,=u.ROOT.glob(u.PREFIX+'*')
        with closing(u.open_db(backup/'accounts.db')) as db:
            self.assertEqual(self.contents(db),self.orig)
            self.assertNotIn('pc_close',u.tables(db))
        u.maintenance(self.files,calendar,backup)
        self.assertNotIn(u.TIMER,self.units | self.enables)
        self.preserved()
        self.assertEqual(u.inventory(), self.before)
        with closing(u.open_db(u.DB)) as db:
            self.assertEqual(db.execute('SELECT count(*) FROM pc_close').fetchone(),(1,))

    def test_health_failure_rolls_back_code_not_database(self):
        with patch.object(u,'health',side_effect=[None,RuntimeError('fixture startup failure')]):
            with self.assertRaisesRegex(RuntimeError, 'fixture startup'):
                u.maintenance(self.files,calendar)
        self.assertEqual(u.inventory(),self.before)
        self.assertNotIn(u.TIMER,self.units | self.enables)
        self.preserved()

    def test_schema_exception_rolls_back_partial_ddl_without_rewriting_data(self):
        class BadSchema:
            @staticmethod
            def schema(db):
                db.execute('CREATE TABLE pc_partial(data TEXT)')
                db.execute("DELETE FROM users")
                raise sqlite3.OperationalError('fixture failure')
        with self.assertRaises(sqlite3.OperationalError):
            u.migrate(u.DB,BadSchema)
        with closing(u.open_db(u.DB)) as db:
            self.assertNotIn('pc_partial',u.tables(db))
        self.preserved()

    def test_foreign_table_blocks_migration_before_stop(self):
        with closing(u.open_db(u.DB,'rw')) as db, db:
            db.execute('CREATE TABLE pc_account(custom TEXT)')
            db.execute("INSERT INTO pc_account VALUES('kept')")
        with self.assertRaises((RuntimeError,sqlite3.Error)):
            u.maintenance(self.files,calendar)
        with closing(u.open_db(u.DB)) as db:
            self.assertEqual(db.execute('SELECT * FROM pc_account').fetchall(), [('kept',)])
            self.assertNotIn('pc_close',u.tables(db))
        self.assertNotIn(('stop',u.SERVICE),self.calls)
        self.preserved()

    def test_unknown_hooks_and_files_are_rejected(self):
        with self.assertRaises(RuntimeError):
            u.hook(self.before[u.ENTRY].replace(u.MUTED.encode(),b''))
        (u.APP/u.MODULE).write_text('# unrelated')
        with self.assertRaises(RuntimeError):
            u.maintenance(self.files,calendar)
        self.assertNotIn(('stop',u.SERVICE),self.calls)
        self.preserved()

    @unittest.skipUnless(importlib.util.find_spec('flask') and
                         importlib.util.find_spec('argon2'), 'Flask and argon2 required')
    def test_upgraded_flask_routes(self):
        from datetime import datetime, timezone
        u.maintenance(self.files,calendar)
        code = u.read(u.APP / u.ENTRY)
        with patch.dict(os.environ, {'UT_DB':str(u.DB)}), patch.dict(sys.modules):
            for name in ('community_extra','community_studio','private_calendar'):
                sys.modules.pop(name,None)
            with patch.object(sys,'path',[str(u.APP),*sys.path]):
                app = ModuleType('test_utauth_private_calendar')
                app.__file__ = str(u.APP/u.ENTRY)
                sys.modules[app.__name__] = app
                exec(compile(code, app.__file__, 'exec'),vars(app))
                client=app.app.test_client()
                msg=dict(op='privateCalendar',action='pull',after=0,v=1,key='a'*64,channel='TDV',ccy='USD')
                path='/ut/v1/pine-social'
                self.assertEqual(client.post(path,json=msg).status_code,401)
                now=int(datetime.now(timezone.utc).timestamp())
                with closing(app.connect()) as db,db:
                    db.execute('INSERT INTO sessions VALUES(?,?,?)',(app.digest('fixture'), 'alicia',now+3600))
                headers={'Authorization':'Bearer fixture'}
                result=client.post(path,json=msg,headers=headers)
                self.assertEqual(result.status_code,200,result.data)
                self.assertEqual(json.loads(result.data)['rows'],[])
                self.assertEqual(client.post(path,json=dict(msg,owner='other'),headers=headers).status_code,400)
                with closing(app.connect()) as db,db:
                    db.execute("INSERT INTO social_muted VALUES('alicia')")
                self.assertEqual(client.post(path,json=msg,headers=headers).status_code,403)

    def test_database_never_created(self):
        other = u.DB.parent/'never-new.db'
        with patch.object(u,'DB',other):
            with self.assertRaises(RuntimeError):
                u.maintenance(self.files,calendar)
            self.assertFalse(other.exists())
        self.preserved()


@unittest.skipUnless(os.environ.get('HUB4_SAMPLE'), 'supply a prior Hub4 package in HUB4_SAMPLE')
class Hub4Tests(InstallTests):
    hub=True


if __name__=='__main__':
    unittest.main()
