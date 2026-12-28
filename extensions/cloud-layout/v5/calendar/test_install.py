"""Exercise in-place install & recovery in a temporary tree. No privileges, services or DB access."""
from contextlib import ExitStack
import os
from pathlib import Path
import sqlite3
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

import build
import install

HERE=Path(__file__).resolve().parent


class InstallTests(unittest.TestCase):
    def setUp(self):
        self.stack=ExitStack()
        self.addCleanup(self.stack.close)
        root=Path(self.stack.enter_context(tempfile.TemporaryDirectory()))
        def mock(obj,key,value):
            return self.stack.enter_context(patch.object(obj,key,value))
        for name in ("APP","WORKER","BACKUPS","UNIT","TIMER","SECRET","DB","FORCE"):
            mock(install,name,root/str(getattr(install,name)).lstrip('/'))
        mock(install.cme,"STATE",root/"state")
        install.cme.STATE.mkdir()
        install.APP.parent.mkdir(parents=True)
        install.BACKUPS.parent.mkdir(parents=True)
        install.DB.parent.mkdir(parents=True)
        install.UNIT.parent.mkdir(parents=True)
        install.SECRET.parent.parent.mkdir(parents=True,exist_ok=True)
        source=(HERE.parent/"service.py").read_text()
        block=build.route(source)
        self.old=source.encode().replace(block,b"")+b"\n# site-specific Hub extensions\n"
        self.new=install.inject(self.old, block)
        install.APP.write_bytes(self.old)
        self.hub=install.APP.parent/"community_hub.py"
        self.hub.write_bytes(b"# existing local extension\n")
        db=sqlite3.connect(install.DB)
        db.execute("CREATE TABLE users(name TEXT)")
        db.execute("INSERT INTO users VALUES('test-user')")
        db.commit()
        db.close()
        self.db=install.DB.read_bytes()
        self.calls=[]
        def ctrl(action,*args,**kwargs):
            self.calls.append((action,*args))
            return "inactive" if action=="is-active" else ""
        mock(install,"system",ctrl)
        mock(install,"active",lambda name: True)
        mock(install,"make_user",lambda:None)
        mock(install,"credentials",lambda:b"{}")
        mock(install,"sync",lambda: b"example")
        mock(install,"verify_https",lambda data:None)
        # Map root-only file ownership checks to the test runner's UID.
        mock(os,"fchown",lambda *a:None)
        orig=Path.stat
        def stat(path,*args,**kwargs):
            value=orig(path,*args,**kwargs)
            if path.is_relative_to(root):
                return SimpleNamespace(**dict((n,0 if n=="st_uid" else getattr(value,n))
                                        for n in dir(value) if n.startswith("st_")))
            return value
        mock(Path,"stat",stat)
        self.payload={p.name:(HERE/p.name).read_bytes() for p in (install.WORKER,install.UNIT,install.TIMER)}
        self.assertIn(b"site-specific Hub",self.new)

    def verify_restored(self):
        self.assertEqual(self.db,install.DB.read_bytes())
        self.assertEqual(self.old,install.APP.read_bytes())
        self.assertEqual(b"# existing local extension\n",self.hub.read_bytes())
        for p in (install.WORKER,install.TIMER,install.UNIT,install.SECRET):
            self.assertFalse(p.exists())

    def test_install_and_rollback(self):
        install.install(self.payload,self.old,self.new,False)
        self.assertEqual(self.new,install.APP.read_bytes())
        self.assertEqual(self.db,install.DB.read_bytes())
        self.assertEqual(install.WORKER.parent.stat().st_mode & 0o777,0o755)
        self.assertEqual(install.SECRET.stat().st_mode & 0o777,0o600)
        self.assertIn(("enable","--now",install.TIMER.name),self.calls)
        install.restore(next(install.BACKUPS.iterdir()))
        self.verify_restored()

    def test_failed_first_sync(self):
        with patch.object(install,"sync",side_effect=RuntimeError("upstream unavailable")):
            with self.assertRaisesRegex(RuntimeError,"upstream unavailable"):
                install.install(self.payload,self.old,self.new,False)
        self.assertNotIn(("restart","utauth.service"),self.calls)
        self.verify_restored()

    def test_failed_proxy_then_rollback(self):
        with patch.object(install,"verify_https",side_effect=RuntimeError("proxy unavailable")):
            with self.assertRaisesRegex(RuntimeError,"proxy unavailable"):
                install.install(self.payload,self.old,self.new,False)
        self.assertEqual(self.calls.count(("restart","utauth.service")),2)
        self.verify_restored()


if __name__=="__main__":
    unittest.main()
