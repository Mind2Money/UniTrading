"""UniTrading PR49 online licensing. Only expose through the local Caddy proxy."""
import hashlib, os, re, secrets, sqlite3, sys, time
from contextlib import closing
from datetime import datetime, timezone
from flask import Flask, request, Response
from argon2 import PasswordHasher
from argon2.exceptions import VerifyMismatchError

app = Flask(__name__)
app.config['MAX_CONTENT_LENGTH'] = 8*1024*1024
db_path = os.getenv('UT_DB', '/var/lib/utauth/accounts.db')
hasher = PasswordHasher(time_cost=3, memory_cost=65536, parallelism=1)
dummy = hasher.hash(secrets.token_hex(32))
prefix = '/ut/v1/'
def connect():
    return sqlite3.connect(db_path, timeout=10)

def init():
    with closing(connect()) as db:
        db.executescript("""
        CREATE TABLE IF NOT EXISTS layout_meta(owner TEXT,title TEXT,rev TEXT,caption TEXT,code TEXT UNIQUE,PRIMARY KEY(owner,title));
        CREATE TABLE IF NOT EXISTS layouts(owner TEXT,title TEXT,rev TEXT,updated INTEGER,data BLOB,PRIMARY KEY(owner,title));
        CREATE TABLE IF NOT EXISTS users(name TEXT PRIMARY KEY, pw TEXT NOT NULL, until INTEGER DEFAULT 0);
        CREATE TABLE IF NOT EXISTS sessions(id TEXT PRIMARY KEY, name TEXT, expiry INTEGER);
        CREATE TABLE IF NOT EXISTS limits(ip TEXT PRIMARY KEY, reset INTEGER, n INTEGER);
        """)

def valid(name):
    return re.fullmatch('[a-z0-9_]{4,32}', name)

def reply(body, status=200):
    return Response(body, status=status, mimetype='text/plain', headers={'Cache-Control':'no-store'})

def digest(token):
    return hashlib.sha256(token.encode()).hexdigest()

def layouts(db,action,now):
    sid=digest(request.headers.get('Authorization','').removeprefix('Bearer '))
    row=db.execute('SELECT name FROM sessions WHERE id=? AND expiry>?',(sid,now)).fetchone()
    if not row: return reply('INVALID',401)
    owner=row[0]
    if action=='layout-index':
        rows=db.execute("""SELECT l.title,l.rev,l.updated,length(l.data),coalesce(m.caption,''),coalesce(m.code,'')
            FROM layouts l LEFT JOIN layout_meta m ON l.owner=m.owner AND l.title=m.title AND l.rev=m.rev
            WHERE l.owner=? ORDER BY l.updated DESC,l.title""",(owner,))
        return reply('UT4\n'+''.join('%s\t%s\t%d\t%d\t%s\t%s\n'%tuple(r) for r in rows))
    if action=='layout-import':
        code=request.get_data().decode('ascii','ignore').strip()
        if not re.fullmatch('[a-zA-Z0-9_-]{32}',code): return reply('CODE',400)
        item=db.execute('SELECT l.data FROM layouts l JOIN layout_meta m USING(owner,title,rev) WHERE m.code=?',(code,)).fetchone()
        if not item:return reply('MISSING',404)
        return Response(item[0],mimetype='application/octet-stream',headers={'Cache-Control':'no-store'})
    if action=='layout-list':
        rows=db.execute('SELECT title,rev,updated,length(data) FROM layouts WHERE owner=? ORDER BY updated DESC,title',(owner,))
        return reply('UT2\n'+''.join('%s\t%s\t%d\t%d\n'%tuple(r) for r in rows))
    title=request.args.get('name','').strip()
    if not 1<=len(title)<=48 or not all(c.isalnum() or c in ' _+.()（）-' for c in title): return reply('NAME',400)
    payload=None
    if action=='layout-save':
        payload=request.get_data()
        if not payload.startswith((b'UTL2',b'UTL3')) or len(payload)<40: return reply('FORMAT',400)
    db.execute('BEGIN IMMEDIATE')
    old=db.execute('SELECT rev FROM layouts WHERE owner=? AND title=?',(owner,title)).fetchone()
    if request.args.get('rev','') != (old[0] if old else ''): return reply('STALE',409)
    if action=='layout-save':
        count,total=db.execute('SELECT count(*),coalesce(sum(length(data)),0) FROM layouts WHERE owner=? AND title<>?',(owner,title)).fetchone()
        if count>=20 or total+len(payload)>32*1024*1024: return reply('QUOTA',422)
        revision=secrets.token_hex(12)
        db.execute('INSERT OR REPLACE INTO layouts VALUES(?,?,?,?,?)',(owner,title,revision,now,payload))
        caption=''.join(c for c in request.args.get('caption','') if c.isprintable())[:64]
        db.execute('INSERT OR REPLACE INTO layout_meta VALUES(?,?,?,?,NULL)',(owner,title,revision,caption))
        if request.args.get('v')=='3': return reply(revision)
        return reply('SAVED')
    if not old: return reply('MISSING',404)
    if action in ('layout-rename','layout-copy'):
        dest=request.args.get('dest','').strip()
        if not 1<=len(dest)<=48 or not all(c.isalnum() or c in ' _+.()（）-' for c in dest):return reply('NAME',400)
        if db.execute('SELECT 1 FROM layouts WHERE owner=? AND title=?',(owner,dest)).fetchone():return reply('DUPLICATE',409)
        revision=secrets.token_hex(12)
        if action=='layout-copy':
            n,total=db.execute('SELECT count(*),sum(length(data)) FROM layouts WHERE owner=?',(owner,)).fetchone()
            size=db.execute('SELECT length(data) FROM layouts WHERE owner=? AND title=?',(owner,title)).fetchone()[0]
            if n>=20 or total+size>32*1024*1024:return reply('QUOTA',422)
        db.execute('INSERT INTO layouts SELECT owner,?,?,?,data FROM layouts WHERE owner=? AND title=?',(dest,revision,now,owner,title))
        db.execute('INSERT INTO layout_meta SELECT owner,?,?,caption,NULL FROM layout_meta WHERE owner=? AND title=? AND rev=?',(dest,revision,owner,title,old[0]))
        if action=='layout-rename':
            db.execute('DELETE FROM layouts WHERE owner=? AND title=?',(owner,title))
            db.execute('DELETE FROM layout_meta WHERE owner=? AND title=?',(owner,title))
        return reply(revision)
    if action in ('layout-share','layout-unshare'):
        code=secrets.token_urlsafe(24) if action=='layout-share' else None
        db.execute("""INSERT INTO layout_meta VALUES(?,?,?,'',?)
          ON CONFLICT(owner,title) DO UPDATE SET rev=excluded.rev, code=excluded.code""",(owner,title,old[0],code))
        return reply(code or 'OFF')
    if action=='layout-get':
        data=db.execute('SELECT data FROM layouts WHERE owner=? AND title=?',(owner,title)).fetchone()[0]
        return Response(data,mimetype='application/octet-stream',headers={'Cache-Control':'no-store'})
    if action=='layout-delete':
        db.execute('DELETE FROM layouts WHERE owner=? AND title=?',(owner,title))
        db.execute('DELETE FROM layout_meta WHERE owner=? AND title=?',(owner,title))
        return reply('DELETED')
    return reply('UNKNOWN',404)

@app.post(prefix+'<action>')
def handle(action):
    now = int(time.time())
    ip = request.headers.get('X-UT-IP') or request.remote_addr
    with closing(connect()) as db, db:
        db.execute('DELETE FROM limits WHERE reset<=?',(now,))
        db.execute('INSERT INTO limits VALUES(?,?,1) ON CONFLICT(ip) DO UPDATE SET n=n+1',(ip,now+60))
        if db.execute('SELECT n FROM limits WHERE ip=?',(ip,)).fetchone()[0]>20:
            return reply('RATE',429)
        db.execute('DELETE FROM sessions WHERE expiry<=?',(now,))
        db.commit()
        if action.startswith('layout-'):
            return layouts(db,action,now)
        if (request.content_length or 0)>4096: return reply('SIZE',413)
        if action in ('check','logout'):
            key = digest(request.headers.get('Authorization','').removeprefix('Bearer '))
            row = db.execute('SELECT until FROM users JOIN sessions USING(name) WHERE id=? AND expiry>?',(key,now)).fetchone()
            if not row:
                return reply('INVALID',401)
            if action=='logout':
                db.execute('DELETE FROM sessions WHERE id=?',(key,))
                return reply('OK')
            return reply(str(row[0])) if row[0]>now else reply('DENIED',403)
        if action not in ('register','login'):
            return reply('UNKNOWN',404)
        name = request.form.get('name','').strip().lower()
        pw = request.form.get('password','')
        if not valid(name) or not 12<=len(pw)<=128:
            return reply('FORMAT',400)
        if action=='register':
            created = db.execute('INSERT OR IGNORE INTO users(name,pw) VALUES(?,?)',(name,hasher.hash(pw))).rowcount
            return reply('CREATED',201) if created else reply('TAKEN',409)
        row = db.execute('SELECT pw FROM users WHERE name=?',(name,)).fetchone()
        try:
            hasher.verify(row[0] if row else dummy,pw)
        except VerifyMismatchError:
            return reply('INVALID',401)
        if not row:
            return reply('INVALID',401)
        token = secrets.token_urlsafe(32)
        db.execute('INSERT INTO sessions VALUES(?,?,?)',(digest(token),name,(253402300799 if request.args.get("remember")=="1" else now+28800)))
        return reply(token)

def manage(args):
    init()
    if args==['init']:
        return
    with closing(connect()) as db, db:
        if args==['list']:
            for name, end in db.execute('SELECT name,until FROM users ORDER BY name'):
                print(name,datetime.fromtimestamp(end,timezone.utc).isoformat() if end else '-',
                      'active' if end>time.time() else 'inactive')
            return
        if len(args)<2 or not valid(args[1].lower()):
            sys.exit('list | grant NAME DAYS | revoke NAME')
        op,name = args[0],args[1].lower()
        db.execute('BEGIN IMMEDIATE')
        if op=='grant' and len(args)==3 and args[2].isdigit() and 1<=int(args[2])<=3650:
            cur=db.execute('UPDATE users SET until=max(until,?)+? WHERE name=?',(int(time.time()),86400*int(args[2]),name))
        elif op=='revoke' and len(args)==2:
            cur=db.execute('UPDATE users SET until=0 WHERE name=?',(name,))
            db.execute('DELETE FROM sessions WHERE name=?',(name,))
        else:
            sys.exit('grant NAME DAYS (1-3650) | revoke NAME')
        if cur.rowcount!=1:
            sys.exit('Unknown account')
        print(op,name,'OK')
if __name__=='__main__':
    manage(sys.argv[1:])
