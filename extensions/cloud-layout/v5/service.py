"""UniTrading PR49 online licensing. Only expose through the local Caddy proxy."""
import hashlib, json, os, re, secrets, sqlite3, sys, time
from contextlib import closing
from getpass import getpass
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
    with closing(connect()) as db, db:
        db.executescript("""
        CREATE TABLE IF NOT EXISTS drawing_templates(
            owner TEXT NOT NULL, tool TEXT NOT NULL, folded TEXT NOT NULL, name TEXT NOT NULL,
            rev TEXT NOT NULL, data BLOB NOT NULL, PRIMARY KEY(owner,tool,folded));
        CREATE TABLE IF NOT EXISTS community_pine(
            id INTEGER PRIMARY KEY AUTOINCREMENT, owner TEXT NOT NULL, title TEXT NOT NULL,
            access TEXT NOT NULL CHECK(access='open'), source TEXT NOT NULL,
            created INTEGER NOT NULL, UNIQUE(owner,title));
        CREATE TABLE IF NOT EXISTS layout_meta(owner TEXT,title TEXT,rev TEXT,caption TEXT,code TEXT UNIQUE,PRIMARY KEY(owner,title));
        CREATE TABLE IF NOT EXISTS layouts(owner TEXT,title TEXT,rev TEXT,updated INTEGER,data BLOB,PRIMARY KEY(owner,title));
        CREATE TABLE IF NOT EXISTS users(name TEXT PRIMARY KEY, pw TEXT NOT NULL, until INTEGER DEFAULT 0);
        CREATE TABLE IF NOT EXISTS sessions(id TEXT PRIMARY KEY, name TEXT, expiry INTEGER);
        CREATE TABLE IF NOT EXISTS manual_saves(owner TEXT NOT NULL, stamp INTEGER NOT NULL);
        CREATE INDEX IF NOT EXISTS manual_saves_owner ON manual_saves(owner,stamp);
        CREATE TABLE IF NOT EXISTS account_labels(owner TEXT NOT NULL, label_id TEXT NOT NULL,
            alias TEXT NOT NULL, PRIMARY KEY(owner,label_id));
        CREATE TABLE IF NOT EXISTS limits(ip TEXT PRIMARY KEY, reset INTEGER, n INTEGER);
        CREATE TABLE IF NOT EXISTS access_state(name TEXT PRIMARY KEY, pending INTEGER, disabled INTEGER);
        CREATE TABLE IF NOT EXISTS devices(sid TEXT PRIMARY KEY, public_id TEXT UNIQUE, platform TEXT,
            created INTEGER, last_seen INTEGER);
        CREATE TRIGGER IF NOT EXISTS device_deleted AFTER DELETE ON sessions
            BEGIN DELETE FROM devices WHERE sid=OLD.id; END;
        CREATE TABLE IF NOT EXISTS stars(owner TEXT,title TEXT,PRIMARY KEY(owner,title));
        CREATE TABLE IF NOT EXISTS versions(owner TEXT,title TEXT,rev TEXT,updated INTEGER,caption TEXT,
            data BLOB, PRIMARY KEY(owner,title,rev));
        """)
        # Only import old invitation state once. A legacy temporary password used
        # to require a second secret, so an admin must reissue it before use.
        db.execute('BEGIN IMMEDIATE')
        if db.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='invitations'").fetchone():
            db.execute("""INSERT OR IGNORE INTO access_state SELECT name,code_hash IS NOT NULL,
                       disabled OR code_hash IS NOT NULL FROM invitations""")
        db.execute("DELETE FROM sessions WHERE name IN (SELECT name FROM access_state WHERE pending OR disabled)")
        db.execute("UPDATE layout_meta SET code=NULL WHERE owner IN (SELECT name FROM access_state WHERE pending OR disabled)")
        for sid, in db.execute("SELECT id FROM sessions LEFT JOIN devices ON id=sid WHERE sid IS NULL").fetchall():
            device(db, sid, 'unknown', 0)

def valid(name):
    return name == '007' or re.fullmatch('[a-z0-9_]{4,32}', name)

def reply(body, status=200):
    return Response(body, status=status, mimetype='text/plain', headers={'Cache-Control':'no-store'})

def digest(token):
    return hashlib.sha256(token.encode()).hexdigest()

def device(db, sid, platform, now):
    if platform not in ('android', 'windows', 'macos'):
        platform = 'unknown'
    db.execute('INSERT INTO devices VALUES(?,?,?,?,?)', (sid,secrets.token_hex(12),platform,now,now))

def clear_access(db, name):
    db.execute('DELETE FROM sessions WHERE name=?', (name,))
    db.execute('UPDATE layout_meta SET code=NULL WHERE owner=?', (name,))

def invite_many(pairs, *, reset=False):
    # Interactive admin tool, never expose credentials in argv or stdout.
    additions = {}
    for name, password in pairs:
        name = name.strip().lower()
        if not valid(name) or name in additions or not 6 <= len(password) <= 128 or not password.strip() or password.casefold()==name:
            sys.exit('Check account names and temporary passwords (6-128 characters)')
        additions[name] = hasher.hash(password)
    if not additions:
        sys.exit('No accounts supplied')
    with closing(connect()) as db, db:
        db.execute('BEGIN IMMEDIATE')
        for name, pw in additions.items():
            if reset:
                if not db.execute('UPDATE users SET pw=? WHERE name=?',(pw,name)).rowcount:
                    sys.exit('Unknown account')
                clear_access(db, name)
            elif not db.execute('INSERT OR IGNORE INTO users(name,pw) VALUES(?,?)',(name,pw)).rowcount:
                sys.exit('Existing account')
            db.execute('INSERT OR REPLACE INTO access_state VALUES(?,1,0)',(name,))

def authenticate(db, action, now):
    name = request.form.get('name','').strip().lower()
    pw = request.form.get('password','')
    if not valid(name) or not 1 <= len(pw) <= 128:
        return reply('FORMAT',400)
    query = """SELECT pw,coalesce(pending,0),coalesce(disabled,0)
               FROM users LEFT JOIN access_state USING(name) WHERE name=?"""
    row = db.execute(query,(name,)).fetchone()
    try:
        hasher.verify(row[0] if row else dummy,pw)
    except VerifyMismatchError:
        return reply('INVALID',401)
    if not row or row[2]:
        return reply('INVALID',401)
    if row[1] and action == 'login':
        return reply('CHANGE_REQUIRED')
    if action == 'activate':
        if not row[1]:
            return reply('INVALID',401)
        new = request.form.get('new_password','')
        if not 12 <= len(new) <= 128 or not new.strip() or new.casefold() in (name,pw.casefold()):
            return reply('FORMAT',400)
        changed = hasher.hash(new)
    # Recheck under the writer lock after the expensive password operations.
    db.execute('BEGIN IMMEDIATE')
    if db.execute(query,(name,)).fetchone() != row:
        return reply('INVALID',401)
    if action == 'activate':
        db.execute('UPDATE users SET pw=? WHERE name=?',(changed,name))
        db.execute('UPDATE access_state SET pending=0 WHERE name=?',(name,))
        clear_access(db,name)
    token = secrets.token_urlsafe(32)
    sid = digest(token)
    expiry = 253402300799 if request.args.get('remember')=='1' else now+28800
    db.execute('INSERT INTO sessions VALUES(?,?,?)',(sid,name,expiry))
    device(db,sid,request.form.get('platform'),now)
    return reply(token)

def devices(db,action,owner,sid):
    if action == 'devices':
        rows = db.execute("""SELECT public_id,platform,created,last_seen,sid=?
            FROM devices JOIN sessions ON sid=id WHERE name=? ORDER BY 5 DESC,last_seen DESC,public_id""",(sid,owner))
        return reply('UTD1\n'+''.join('%s\t%s\t%d\t%d\t%d\n'%r for r in rows))
    target=request.form.get('id','')
    if not re.fullmatch('[0-9a-f]{24}',target):
        return reply('DEVICE',400)
    deleted=db.execute("""DELETE FROM sessions WHERE name=? AND id<>? AND
        id=(SELECT sid FROM devices WHERE public_id=?)""",(owner,sid,target)).rowcount
    return reply('OK') if deleted else reply('MISSING',404)

def keep_previous(db, owner, title):
    db.execute("""INSERT INTO versions SELECT l.owner,l.title,l.rev,l.updated,coalesce(m.caption,''),l.data
        FROM layouts l LEFT JOIN layout_meta m USING(owner,title,rev)
        WHERE l.owner=? AND l.title=?""",(owner,title))
    db.execute("""DELETE FROM versions WHERE owner=? AND title=? AND rowid NOT IN
        (SELECT rowid FROM versions WHERE owner=? AND title=? ORDER BY rowid DESC LIMIT 3)""",
        (owner,title,owner,title))

def layouts(db,action,now,owner):
    # The authenticated transaction already holds BEGIN IMMEDIATE. Reserve an attempt
    # before revision checking so a conflict also counts across devices and workers.
    if action=='layout-save-now':
        stamp=time.time_ns()//1_000_000
        db.execute('DELETE FROM manual_saves WHERE owner=? AND stamp<=?',(owner,stamp-60000))
        times=db.execute('SELECT stamp FROM manual_saves WHERE owner=? ORDER BY stamp',(owner,)).fetchall()
        if len(times)>=2:
            result=reply('MANUAL_RATE',429)
            result.headers['Retry-After']=str(max(1,(times[0][0]+60000-stamp+999)//1000))
            return result
        db.execute('INSERT INTO manual_saves VALUES(?,?)',(owner,stamp))
        if not request.args.get('rev'):return reply('STALE',409)
        action='layout-save'
    if action=='layout-migrate-stars':
        # Merge this installation's old local-only stars once, without clearing another device's choices.
        lines=request.get_data().decode('utf-8').splitlines()
        for title in lines[:20]:
            db.execute('INSERT OR IGNORE INTO stars SELECT owner,title FROM layouts WHERE owner=? AND title=?',(owner,title))
        return reply('OK')
    if action=='layout-index':
        rows=db.execute("""SELECT l.title,l.rev,l.updated,length(l.data),coalesce(m.caption,''),coalesce(m.code,''),
            EXISTS(SELECT 1 FROM stars s WHERE s.owner=l.owner AND s.title=l.title),
            (SELECT count(*) FROM versions v WHERE v.owner=l.owner AND v.title=l.title)
            FROM layouts l LEFT JOIN layout_meta m ON l.owner=m.owner AND l.title=m.title AND l.rev=m.rev
            WHERE l.owner=? ORDER BY l.updated DESC,l.title""",(owner,))
        return reply('UT4\n'+''.join('%s\t%s\t%d\t%d\t%s\t%s\t%d\t%d\n'%tuple(r) for r in rows))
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
    old=db.execute('SELECT rev FROM layouts WHERE owner=? AND title=?',(owner,title)).fetchone()
    if request.args.get('rev','') != (old[0] if old else ''): return reply('STALE',409)
    if action=='layout-save':
        count,total=db.execute('SELECT count(*),coalesce(sum(length(data)),0) FROM layouts WHERE owner=? AND title<>?',(owner,title)).fetchone()
        if count>=20 or total+len(payload)>32*1024*1024: return reply('QUOTA',422)
        if old: keep_previous(db,owner,title)
        revision=secrets.token_hex(12)
        db.execute('INSERT OR REPLACE INTO layouts VALUES(?,?,?,?,?)',(owner,title,revision,now,payload))
        caption=''.join(c for c in request.args.get('caption','') if c.isprintable())[:64]
        db.execute('INSERT OR REPLACE INTO layout_meta VALUES(?,?,?,?,NULL)',(owner,title,revision,caption))
        if request.args.get('v')=='3': return reply(revision)
        return reply('SAVED')
    if not old: return reply('MISSING',404)
    if action=='layout-favorite':
        state=request.args.get('on')
        if state not in ('0','1'): return reply('STATE',400)
        db.execute('INSERT OR IGNORE INTO stars VALUES(?,?)' if state=='1' else
                   'DELETE FROM stars WHERE owner=? AND title=?',(owner,title))
        return reply(state)
    if action=='layout-history':
        rows=db.execute("""SELECT rev,updated,length(data) FROM versions
            WHERE owner=? AND title=? ORDER BY rowid DESC""",(owner,title))
        return reply('UTH1\n'+''.join('%s\t%d\t%d\n'%r for r in rows))
    if action=='layout-restore':
        source=request.args.get('source','')
        prior=db.execute('SELECT caption,data FROM versions WHERE owner=? AND title=? AND rev=?',
                         (owner,title,source)).fetchone()
        if not prior:return reply('MISSING',404)
        size=db.execute('SELECT coalesce(sum(length(data)),0) FROM layouts WHERE owner=? AND title<>?',(owner,title)).fetchone()[0]
        if size+len(prior[1])>32*1024*1024:return reply('QUOTA',422)
        keep_previous(db,owner,title)
        revision=secrets.token_hex(12)
        db.execute('UPDATE layouts SET rev=?,updated=?,data=? WHERE owner=? AND title=?',(revision,now,prior[1],owner,title))
        db.execute('INSERT OR REPLACE INTO layout_meta VALUES(?,?,?,?,NULL)',(owner,title,revision,prior[0]))
        return reply(revision)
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
            db.execute('UPDATE stars SET title=? WHERE owner=? AND title=?',(dest,owner,title))
            db.execute('UPDATE versions SET title=? WHERE owner=? AND title=?',(dest,owner,title))
            db.execute('DELETE FROM layouts WHERE owner=? AND title=?',(owner,title))
            db.execute('DELETE FROM layout_meta WHERE owner=? AND title=?',(owner,title))
        return reply(revision)
    if action in ('layout-share','layout-unshare'):
        code=secrets.token_urlsafe(24) if action=='layout-share' else None
        db.execute("""INSERT INTO layout_meta VALUES(?,?,?,'',?)
          ON CONFLICT(owner,title) DO UPDATE SET rev=excluded.rev, code=excluded.code""",(owner,title,old[0],code))
        return reply(code or 'OFF')
    if action=='layout-get':
        # A client holding this exact revision still has to pass owner and revision checks.
        if request.args.get('cached')==old[0]:
            return reply('UNCHANGED')
        data=db.execute('SELECT data FROM layouts WHERE owner=? AND title=?',(owner,title)).fetchone()[0]
        return Response(data,mimetype='application/octet-stream',headers={'Cache-Control':'no-store'})
    if action=='layout-delete':
        db.execute('DELETE FROM stars WHERE owner=? AND title=?',(owner,title))
        db.execute('DELETE FROM versions WHERE owner=? AND title=?',(owner,title))
        db.execute('DELETE FROM layouts WHERE owner=? AND title=?',(owner,title))
        db.execute('DELETE FROM layout_meta WHERE owner=? AND title=?',(owner,title))
        return reply('DELETED')
    return reply('UNKNOWN',404)

PINE_OPS = ('pine-index', 'pine-get', 'pine-publish', 'pine-delete')

def pine(db, action, now, owner):
    # No code evaluation on the HTTP server. Only open indicators use this table.
    def output(data):
        return reply(json.dumps(data, ensure_ascii=False, separators=(',', ':')))
    try:
        data = json.loads(request.get_data().decode('utf-8'))
    except (ValueError, RecursionError):
        return reply('FORMAT', 400)
    if not isinstance(data, dict):
        return reply('FORMAT', 400)
    if action == 'pine-publish':
        title, source = data.get('title'), data.get('source')
        if (set(data) != {'access','title','source'} or data['access'] != 'open' or
            not isinstance(title, str) or not isinstance(source, str) or
            not title.strip() or len(title) > 96 or not 1 <= len(source) <= 262144 or
            re.search(r'[\x00-\x1f\x7f-\x9f\u202a-\u202e\u2066-\u2069]', title) or
            '\0' in source or not re.search(r'(?m)^\s*(indicator|study)\s*\(',source)):
            return reply('FORMAT',400)
        try:
            title.encode('utf-8')
            source.encode('utf-8')
        except UnicodeError:
            return reply('FORMAT',400)
        try:
            cur = db.execute("INSERT INTO community_pine(owner,title,access,source,created) VALUES(?,?,'open',?,?)",
                             (owner,title.strip(),source,now))
        except sqlite3.IntegrityError:
            return reply('EXISTS',409)
        return output(dict(id=cur.lastrowid, title=title.strip(), mine=True, access='open'))
    if action == 'pine-index':
        before = data.get('before',0)
        if type(before) != int or not 0 <= before < 2**63:
            return reply('FORMAT',400)
        rows = db.execute("""SELECT id,title,owner=?,owner FROM community_pine
            WHERE access='open' AND (?=0 OR id<?) ORDER BY id DESC LIMIT 31""",(owner,before,before)).fetchall()
        # Older clients use strict JSON decoding. Only opt-in readers receive the authenticated author.
        authors = data.get('authors') is True
        return output(dict(items=[dict(id=i,title=t,mine=bool(m),access='open',
                                       **({'author': author} if authors else {})) for i,t,m,author in rows[:30]],
                           more=len(rows)>30))
    ident = data.get('id')
    if type(ident) != int or not 0 < ident < 2**63:
        return reply('FORMAT',400)
    if action == 'pine-delete':
        removed = db.execute("DELETE FROM community_pine WHERE id=? AND owner=? AND access='open'", (ident,owner))
        return reply('OK') if removed.rowcount else reply('NOT_FOUND',404)
    if action == 'pine-get':
        row = db.execute("SELECT source FROM community_pine WHERE id=? AND access='open'",(ident,)).fetchone()
        return reply(row[0]) if row else reply('NOT_FOUND',404)
    return reply('UNKNOWN',404)

def account_labels(db, owner):
    # IDs are scoped digests. Clients request only their currently connected accounts.
    try:
        data=json.loads(request.get_data())
        if not isinstance(data,dict) or set(data)!={'op','items'}:return reply('FORMAT',400)
        op,items=data['op'],data['items']
        if op not in ('save','load') or not isinstance(items,dict) or not 1<=len(items)<=500:
            return reply('FORMAT',400)
        for key,value in items.items():
            if not re.fullmatch('[0-9a-f]{64}',key) or not isinstance(value,str):return reply('FORMAT',400)
            if op=='load':
                if value:return reply('FORMAT',400)
            elif not value or value!=value.strip() or len(value.encode('utf-16-le'))>60 or any(ord(c)<32 for c in value):
                return reply('FORMAT',400)
    except (ValueError,UnicodeError,RecursionError):
        return reply('FORMAT',400)
    if op=='save':
        existing={r[0] for r in db.execute('SELECT label_id FROM account_labels WHERE owner=?',(owner,))}
        if len(existing|set(items))>2000:return reply('QUOTA',422)
        db.executemany('INSERT OR REPLACE INTO account_labels VALUES(?,?,?)',
                       [(owner,k,v) for k,v in items.items()])
        return reply('OK')
    query='SELECT label_id,alias FROM account_labels WHERE owner=? AND label_id IN ('+','.join('?' for _ in items)+')'
    return reply(json.dumps(dict(db.execute(query,(owner,*items))),ensure_ascii=False))

def drawing_templates(db, owner):
    """Private, per-tool versioned presets. Already inside the session's writer transaction."""
    try:
        body=json.loads(request.get_data().decode('utf-8'))
        if not isinstance(body,dict) or set(body)!={'tool','op','name','revision','settings'}:
            return reply('FORMAT',400)
        tool,op,name,rev,value=(body[k] for k in ('tool','op','name','revision','settings'))
        if not all(isinstance(s,str) for s in (tool,op,name,rev)) or not re.fullmatch('[A-Z][A-Z0-9_]{0,63}',tool):
            return reply('FORMAT',400)
        if op=='list':
            if name or rev or value is not None:
                return reply('FORMAT',400)
        elif op in ('save','delete'):
            if (not name or name!=name.strip() or len(name.encode('utf-16-le'))>96 or
                re.search(r'[\x00-\x1f\x7f-\x9f\u202a-\u202e\u2066-\u2069]',name) or
                (rev and not re.fullmatch('[a-f0-9]{24}',rev))):
                return reply('FORMAT',400)
            if op=='save':
                if (not isinstance(value,dict) or
                    set(value)!={'style','levels','levels2','levels3','params','hiddenIntervals','visibility','position'} or
                    any(not isinstance(value[k],dict) for k in ('style','params','visibility','position')) or
                    any(not isinstance(value[k],list) for k in ('levels','levels2','levels3','hiddenIntervals')) or
                    any(type(v) not in (float,int) for v in value['params'].values())):
                    return reply('FORMAT',400)
                payload=json.dumps(value,ensure_ascii=False,allow_nan=False,separators=(',',':')).encode()
                if len(payload)>65536:
                    return reply('SIZE',413)
            elif value is not None or not rev:
                return reply('FORMAT',400)
        else:
            return reply('FORMAT',400)
    except (ValueError, UnicodeError, RecursionError):
        return reply('FORMAT',400)
    if op!='list':
        key=(owner,tool,name.casefold())
        old=db.execute('SELECT name,rev,length(data) FROM drawing_templates WHERE owner=? AND tool=? AND folded=?',key).fetchone()
        if (old and (old[0]!=name or old[1]!=rev)) or (not old and rev):
            return reply('CONFLICT',409)
        if op=='delete':
            db.execute('DELETE FROM drawing_templates WHERE owner=? AND tool=? AND folded=?',key)
        else:
            n,size=db.execute('SELECT count(*),coalesce(sum(length(data)),0) FROM drawing_templates WHERE owner=? AND tool=?',key[:2]).fetchone()
            total=db.execute('SELECT coalesce(sum(length(data)),0) FROM drawing_templates WHERE owner=?',(owner,)).fetchone()[0]
            delta=len(payload)-(old[2] if old else 0)
            if (not old and n>=100) or size+delta>2*1024*1024 or total+delta>8*1024*1024:
                return reply('FULL',422)
            db.execute('INSERT OR REPLACE INTO drawing_templates(owner,tool,folded,name,rev,data) VALUES(?,?,?,?,?,?)',
                       (*key,name,secrets.token_hex(12),payload))
    entries=[dict(name=n,revision=r,settings=json.loads(data)) for n,r,data in
             db.execute('SELECT name,rev,data FROM drawing_templates WHERE owner=? AND tool=? ORDER BY rowid',(owner,tool))]
    return reply(json.dumps(dict(tool=tool,entries=entries),ensure_ascii=False,separators=(',',':')))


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
        if action in ('drawing-templates','subaccount-aliases'):
            if len(request.get_data())>128*1024: return reply('SIZE',413)
        elif action in PINE_OPS:
            if len(request.get_data()) > (2*1024*1024 if action=='pine-publish' else 4096):
                return reply('SIZE',413)
        elif not action.startswith('layout-') and (request.content_length or 0)>4096: return reply('SIZE',413)
        if action=='register':
            return reply('CLOSED',403)
        if action in ('login','activate'):
            return authenticate(db,action,now)
        # Read the request before locking so a slow uploader cannot stall revocation.
        if action.startswith('layout-'):
            request.get_data()
        sid=digest(request.headers.get('Authorization','').removeprefix('Bearer '))
        db.execute('BEGIN IMMEDIATE')
        row=db.execute("""SELECT name,until FROM users JOIN sessions USING(name)
            LEFT JOIN access_state USING(name) WHERE id=? AND expiry>?
            AND NOT coalesce(disabled,0) AND NOT coalesce(pending,0)""",(sid,now)).fetchone()
        if not row: return reply('INVALID',401)
        owner,end=row
        db.execute('UPDATE devices SET last_seen=? WHERE sid=?',(now,sid))
        if action=='logout':
            db.execute('DELETE FROM sessions WHERE id=?',(sid,))
            return reply('OK')
        if action=='check':
            return reply(str(end)) if end>now else reply('DENIED',403)
        if action=='subaccount-aliases':
            return account_labels(db,owner)
        if action=='drawing-templates':
            return drawing_templates(db,owner)
        if action in PINE_OPS:
            return pine(db,action,now,owner)
        if action in ('devices','device-revoke'):
            return devices(db,action,owner,sid)
        if action.startswith('layout-'):
            return layouts(db,action,now,owner)
        return reply('UNKNOWN',404)

def manage(args):
    init()
    if args==['init']:
        return
    if len(args)==2 and args[0] in ('invite','reinvite'):
        invite_many([(args[1],getpass('Temporary password: '))],reset=args[0]=='reinvite')
        return
    if args==['invite-batch']:
        invite_many([line.rstrip('\r\n').split('\t',1) for line in sys.stdin if line.strip()])
        return
    with closing(connect()) as db, db:
        if args==['invites']:
            for name,pending,disabled in db.execute('SELECT name,pending,disabled FROM access_state ORDER BY name'):
                print(name,'suspended' if disabled else 'pending' if pending else 'activated')
            return
        if args==['list']:
            for name, end in db.execute('SELECT name,until FROM users ORDER BY name'):
                print(name,datetime.fromtimestamp(end,timezone.utc).isoformat() if end else '-',
                      'active' if end>time.time() else 'inactive')
            return
        if len(args)<2 or not valid(args[1].lower()):
            sys.exit('list | grant NAME DAYS | revoke NAME | invite NAME | invite-batch | reinvite NAME | suspend NAME | invites')
        op,name = args[0],args[1].lower()
        db.execute('BEGIN IMMEDIATE')
        if op=='grant' and len(args)==3 and args[2].isdigit() and 1<=int(args[2])<=3650:
            cur=db.execute('UPDATE users SET until=max(until,?)+? WHERE name=?',(int(time.time()),86400*int(args[2]),name))
        elif op=='suspend' and len(args)==2:
            cur=db.execute('''INSERT INTO access_state SELECT name,0,1 FROM users WHERE name=?
                ON CONFLICT(name) DO UPDATE SET disabled=1''',(name,))
            clear_access(db,name)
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
