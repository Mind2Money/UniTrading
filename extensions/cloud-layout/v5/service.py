"""UniTrading PR49 online licensing. Only expose through the local Caddy proxy."""
import base64, struct, hashlib, json, os, re, secrets, sqlite3, sys, time
from contextlib import closing, nullcontext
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
        # The database lives on a local disk. Readers need not block the short
        # rate-limit, activity and posting transactions.
        db.execute('PRAGMA journal_mode=WAL')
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
        CREATE INDEX IF NOT EXISTS expiry_sessions ON sessions(expiry);
        CREATE INDEX IF NOT EXISTS expiry_limits ON limits(reset);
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
        pine_schema(db)
        social_schema(db)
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
    if platform not in ('android', 'windows', 'macos', 'ios'):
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

PINE_OPS = ('pine-index', 'pine-get', 'pine-publish', 'pine-delete', 'pine-seal',
            'pine-trust', 'pine-license', 'pine-members', 'pine-grant', 'pine-revoke')

def pine_schema(db):
    # Preserve both public IDs and the AUTOINCREMENT high water mark, including deleted rows.
    if "sealed" not in {r[1] for r in db.execute('PRAGMA table_info(community_pine)')}:
        previous = db.execute("SELECT seq FROM sqlite_sequence WHERE name='community_pine'").fetchone()
        db.execute("ALTER TABLE community_pine RENAME TO pine_legacy")
        db.execute("""CREATE TABLE community_pine(
            id INTEGER PRIMARY KEY AUTOINCREMENT, owner TEXT NOT NULL, title TEXT NOT NULL,
            access TEXT NOT NULL, source TEXT, created INTEGER NOT NULL, sealed BLOB, wrapped BLOB,
            CHECK((access='open' AND source IS NOT NULL AND sealed IS NULL AND wrapped IS NULL)
              OR (access IN ('protected','invite') AND source IS NULL AND sealed IS NOT NULL AND wrapped IS NOT NULL)),
            UNIQUE(owner,title))""")
        db.execute("""INSERT INTO community_pine(id,owner,title,access,source,created)
                   SELECT id,owner,title,access,source,created FROM pine_legacy""")
        db.execute("DROP TABLE pine_legacy")
        if previous:
            db.execute("UPDATE sqlite_sequence SET seq=max(seq,?) WHERE name='community_pine'", previous)
    db.execute("""CREATE TABLE IF NOT EXISTS pine_members(
        script INTEGER NOT NULL, username TEXT NOT NULL, expires INTEGER NOT NULL,
        PRIMARY KEY(script, username))""")
    db.execute("""CREATE TRIGGER IF NOT EXISTS pine_removed AFTER DELETE ON community_pine
                BEGIN DELETE FROM pine_members WHERE script=OLD.id; END""")

def pine_key_path():
    return os.environ.get('UT_PINE_KEYS', db_path + '.pine-keys')

def pine_provision():
    from cryptography.hazmat.primitives.asymmetric import ec
    from cryptography.hazmat.primitives import serialization as ser
    private = ec.generate_private_key(ec.SECP256R1())
    raw = private.private_bytes(ser.Encoding.DER,ser.PrivateFormat.PKCS8,ser.NoEncryption())
    with closing(connect()) as db, db:
        db.execute('BEGIN IMMEDIATE')
        if db.execute("SELECT 1 FROM community_pine WHERE sealed IS NOT NULL LIMIT 1").fetchone():
            raise SystemExit('Existing sealed scripts require the original key backup')
        fd = os.open(pine_key_path(), os.O_WRONLY|os.O_CREAT|os.O_EXCL, 0o600)
        with os.fdopen(fd,'wb') as f:
            f.write(secrets.token_bytes(32) + raw)
            f.flush()
            os.fsync(f.fileno())

def pine_keys():
    from cryptography.hazmat.primitives import serialization as ser
    from cryptography.hazmat.primitives.ciphers.aead import AESGCM
    with open(pine_key_path(),'rb') as f:
        if os.fstat(f.fileno()).st_mode & 0o077:
            raise PermissionError('Unsafe Pine key permissions')
        raw = f.read()
    return AESGCM(raw[:32]), ser.load_der_private_key(raw[32:], None)

def pine_output(**fields):
    return reply(json.dumps(fields, ensure_ascii=False, separators=(',', ':')))

def b64(raw):
    return base64.b64encode(raw).decode('ascii')

def pine_validate(program):
    """Bounded UTP1 structural preflight only. Semantic checks remain in PineCompiler."""
    import io, math
    stream = io.BytesIO(program)
    nodes, items = 65536, 131072
    calls, history = set(), set()
    def check(ok):
        if not ok:
            raise ValueError('Invalid program')
    def read(n):
        part=stream.read(n)
        check(len(part)==n)
        return part
    def number(limit=262144):
        value=int.from_bytes(read(4),'big')
        check(value<=limit)
        return value
    def flag():
        value=read(1)[0]
        check(value<=1)
        return value
    def text():
        return read(number(1048576)).decode('utf8')
    def many(item):
        nonlocal items
        size=number(65536)
        items-=size
        check(items>=0)
        for _ in range(size):
            item()
    def node(depth, statement=False, allowed=None):
        nonlocal nodes
        nodes-=1
        check(depth<=96 and nodes>=0 and number()>0)
        tag=read(1)[0]
        check(1<=tag<=16 and (allowed is None or tag in allowed))
        def expr():
            node(depth+1)
        def block():
            many(lambda: node(depth+1,True))
        def optional():
            if flag(): text()
        def maybe():
            if flag(): expr()
        def line():
            check(number()>0)
        if statement:
            if tag==1:
                text(); expr(); flag(); optional(); flag(); optional()
            elif tag in (2,3):
                text(); text(); expr()
            elif tag==4: expr()
            elif tag==5:
                many(text); expr()
            elif tag==6:
                text(); many(lambda: (text(),optional(),optional(),maybe(),line())); block(); flag()
            elif tag==7:
                text(); many(lambda: (text(),text(),line()))
            elif tag==8:
                text(); many(lambda: (text(),text(),maybe(),line(),flag()))
            elif tag==9:
                expr(); block()
            elif tag==12:
                expr(); block(); block()
            elif tag==13:
                maybe(); block()
            elif tag==14:
                maybe(); many(lambda: (maybe(),block(),line()))
            elif tag==15:
                text(); expr(); expr(); maybe(); block()
            elif tag==16:
                text(); expr(); block(); optional()
            return
        if tag in (1,2): check(math.isfinite(struct.unpack('>d',read(8))[0]))
        elif tag==3: flag()
        elif tag in (4,5,6): text()
        elif tag==7:
            expr(); text()
        elif tag==8:
            text(); expr()
        elif tag==9:
            expr(); text(); expr()
        elif tag==10:
            expr(); expr(); expr()
        elif tag==11: many(expr)
        elif tag in (12,13,14): node(depth+1,True,{12:(9,15,16),13:(12,),14:(14,)}[tag])
        elif tag==15:
            expr(); expr()
            site=number(65535)
            check(site not in history)
            history.add(site)
        elif tag==16:
            text(); many(lambda: (optional(),expr()))
            site=number(65535)
            check(site not in calls)
            calls.add(site)
            flag()
    flag(); flag()
    many(lambda: node(0,True))
    check(not stream.read(1) and len(calls)>0)

def pine_seal(db, owner, now, data):
    if set(data) != {'access','title','program','engine'} or data['access'] not in ('invite','protected'):
        return reply('FORMAT',400)
    title = data['title']
    if (type(data['engine']) != int or data['engine'] != 1 or not isinstance(title,str)
        or not 1 <= len(title.strip()) <= 96 or re.search(r'[\x00-\x1f\x7f-\x9f\u202a-\u202e\u2066-\u2069\ud800-\udfff]',title)):
        return reply('FORMAT',400)
    title = title.strip()
    if not isinstance(data['program'],str):
        return reply('FORMAT',400)
    try:
        program = base64.b64decode(data['program'],validate=True)
    except ValueError:
        return reply('FORMAT',400)
    if (not 12 <= len(program) <= 4194304 or max(program[:2]) > 1
          or not 1 <= int.from_bytes(program[2:6],'big') <= 65536):
        return reply('FORMAT',400)
    try:
        pine_validate(program)
    except (ValueError, RecursionError):
        return reply('FORMAT',400)
    if db.execute("SELECT 1 FROM community_pine WHERE owner=? AND title=?",(owner,title)).fetchone():
        return reply('EXISTS',409)
    count, used = db.execute("SELECT count(*),coalesce(sum(length(sealed)),0) FROM community_pine WHERE owner=? AND sealed IS NOT NULL",(owner,)).fetchone()
    if count >= 100 or used + len(program) + 184 > 32*1024*1024:
        return reply('SIZE',413)
    # BEGIN IMMEDIATE covers the allocation through the final INSERT, including the unique title.
    ident = db.execute("SELECT coalesce((SELECT seq FROM sqlite_sequence WHERE name='community_pine'),0)+1").fetchone()[0]
    from cryptography.hazmat.primitives.asymmetric import ec
    from cryptography.hazmat.primitives import hashes
    from cryptography.hazmat.primitives.ciphers.aead import AESGCM
    master, signer = pine_keys()
    secret = AESGCM.generate_key(bit_length=256)
    nonce = secrets.token_bytes(12)
    header = struct.pack('>4sIQQ12sI',b'UTP1',1,ident,1,nonce,len(program)+16)
    blob = header + AESGCM(secret).encrypt(nonce,program,header)
    packet = blob + signer.sign(blob,ec.ECDSA(hashes.SHA256()))
    wrap = secrets.token_bytes(12)
    wrapped = wrap + master.encrypt(wrap,secret,hashlib.sha256(packet).digest())
    db.execute("""INSERT INTO community_pine(id,owner,title,access,created,sealed,wrapped)
                  VALUES(?,?,?,?,?,?,?)""",(ident,owner,title,data['access'],now,packet,wrapped))
    return pine_output(id=ident, title=title, author=owner, mine=True, access=data['access'], allowed=True)

def pine_access(db, action, now, owner, sid, data):
    if action == 'pine-seal':
        return pine_seal(db,owner,now,data)
    if action == 'pine-trust':
        from cryptography.hazmat.primitives import serialization as ser
        key = pine_keys()[1].public_key()
        return reply(b64(key.public_bytes(ser.Encoding.DER, ser.PublicFormat.SubjectPublicKeyInfo)))
    i = data.get('id')
    if type(i)!=int or not 0<i<2**63:
        return reply('FORMAT',400)
    row=db.execute("SELECT owner,access FROM community_pine WHERE id=? AND access!='open'",(i,)).fetchone()
    if not row:
        return reply('NOT_FOUND',404)
    author, mode=row
    if action == 'pine-license':
        # An authenticated session already owns one device entry. Never trust a submitted device ID.
        device = db.execute("""SELECT public_id,expiry FROM devices JOIN sessions ON sid=id
                            WHERE sid=? AND name=? AND expiry>?""",(sid,owner,now)).fetchone()
        if not device:
            return reply('INVALID',401)
        deadline=min(device[1], now + 900)
        if mode=='invite' and owner!=author:
            permission=db.execute("SELECT expires FROM pine_members WHERE script=? AND username=?",(i,owner)).fetchone()
            if not permission or 0 < permission[0] <= now:
                return reply('DENIED',403)
            if permission[0]:
                deadline=min(deadline, permission[0])
        from cryptography.exceptions import InvalidTag, UnsupportedAlgorithm
        from cryptography.hazmat.primitives.asymmetric import ec, padding, rsa
        from cryptography.hazmat.primitives import hashes, serialization as ser
        if set(data)!={'id','client','challenge'} or not isinstance(data['client'],str) or not isinstance(data['challenge'],str):
            return reply('FORMAT',400)
        try:
            challenge=base64.b64decode(data['challenge'],validate=True)
            key=ser.load_der_public_key(base64.b64decode(data['client'],validate=True))
        except (ValueError, TypeError, UnsupportedAlgorithm):
            return reply('FORMAT',400)
        if len(challenge)!=32 or not isinstance(key,rsa.RSAPublicKey) or key.key_size!=2048 or key.public_numbers().e!=65537:
            return reply('FORMAT',400)
        packet, wrapped=db.execute("SELECT sealed,wrapped FROM community_pine WHERE id=?",(i,)).fetchone()
        master,signer=pine_keys()
        fingerprint=hashlib.sha256(packet).digest()
        try:
            secret=master.decrypt(wrapped[:12],wrapped[12:],fingerprint)
        except InvalidTag:
            return reply('KEY_SERVICE',503)
        sealed=key.encrypt(secret,padding.OAEP(mgf=padding.MGF1(hashes.SHA256()),algorithm=hashes.SHA256(),label=None))
        # The signed challenge makes the response single-request, even on the same device.
        body = b'UTL1'+struct.pack('>QQQ',i,now,deadline)+challenge+fingerprint+sealed+device[0].encode('ascii')
        return pine_output(packet=b64(packet), key=b64(sealed), issued=now, expires=deadline, device=device[0],
                           proof=b64(signer.sign(body,ec.ECDSA(hashes.SHA256()))))
    if author!=owner or mode!='invite':
        return reply('DENIED',403)
    if action=='pine-members':
        rows=db.execute("SELECT username,expires FROM pine_members WHERE script=? ORDER BY username",(i,))
        return pine_output(members=[dict(username=u,expires=e,active=e==0 or e>now) for u,e in rows])
    name=data.get('username')
    if not isinstance(name,str) or not valid(name.strip().lower()) or name.strip().lower()==owner:
        return reply('FORMAT',400)
    name=name.strip().lower()
    if action=='pine-revoke':
        db.execute("DELETE FROM pine_members WHERE script=? AND username=?",(i,name))
        return reply('OK')
    days=data.get('days')
    if type(days)!=int or not 0<=days<=3650:
        return reply('FORMAT',400)
    if not db.execute("""SELECT 1 FROM users LEFT JOIN access_state USING(name)
                      WHERE name=? AND NOT coalesce(disabled,0)""",(name,)).fetchone():
        return reply('USER',422)
    if not db.execute("SELECT 1 FROM pine_members WHERE script=? AND username=?",(i,name)).fetchone() and db.execute(
        "SELECT count(*) FROM pine_members WHERE script=?",(i,)).fetchone()[0]>=500:
        return reply('SIZE',413)
    db.execute("""INSERT INTO pine_members VALUES(?,?,?) ON CONFLICT(script,username)
                DO UPDATE SET expires=excluded.expires""",(i,name,now+days*86400 if days else 0))
    return reply('OK')

def pine(db, action, now, owner, sid=None):
    # No script evaluation here. Only open indicators have a source column value.
    def output(data):
        return reply(json.dumps(data, ensure_ascii=False, separators=(',', ':')))
    try:
        data = json.loads(request.get_data().decode('utf-8'))
    except (ValueError, RecursionError):
        return reply('FORMAT', 400)
    if not isinstance(data, dict):
        return reply('FORMAT', 400)
    if action not in ('pine-index','pine-get','pine-publish','pine-delete'):
        try:
            return pine_access(db,action,now,owner,sid,data)
        except (OSError,ImportError,ValueError):
            return reply('KEY_SERVICE',503)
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
        if data.get('protocol') == 2:
            exact=data.get('id',0)
            if type(exact) is not int or not 0<=exact<2**63:return reply('FORMAT',400)
            rows = db.execute("""SELECT id,title,owner,access,access!='invite' OR owner=? OR EXISTS(
                SELECT 1 FROM pine_members WHERE script=id AND username=? AND (expires=0 OR expires>?))
                FROM community_pine WHERE (?=0 OR id<?) AND (?=0 OR id=?) ORDER BY id DESC LIMIT 31""",(owner,owner,now,before,before,exact,exact)).fetchall()
            return output(dict(items=[dict(id=i,title=t,mine=a==owner,access=k,author=a,allowed=bool(ok))
                               for i,t,a,k,ok in rows[:30]],more=len(rows)>30))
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
        removed = db.execute("DELETE FROM community_pine WHERE id=? AND owner=?", (ident,owner))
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


# Social records share the authenticated community session, never a broker session.
def social_day(now):
    from datetime import timedelta
    from zoneinfo import ZoneInfo
    # Community cutover for feeds without an exchange date. Do not call it a broker date.
    return (datetime.fromtimestamp(now, ZoneInfo("America/Chicago")) + timedelta(hours=7)).date().isoformat()


def social_schema(db):
    for stmt in (
        """CREATE TABLE IF NOT EXISTS follows(who TEXT,author TEXT,PRIMARY KEY(who,author))""",
        """CREATE INDEX IF NOT EXISTS by_author ON follows(author)""",
        """CREATE TABLE IF NOT EXISTS social_day(id INTEGER PRIMARY KEY AUTOINCREMENT,
            day TEXT NOT NULL,author TEXT NOT NULL,origin TEXT NOT NULL,account_key TEXT NOT NULL,
            board TEXT NOT NULL,amount INTEGER NOT NULL,ccy TEXT NOT NULL,snapshot INTEGER NOT NULL,
            reported_day TEXT NOT NULL,alias TEXT NOT NULL,note TEXT NOT NULL,
            public INTEGER NOT NULL,ranking INTEGER NOT NULL,updated INTEGER NOT NULL,
            verified INTEGER DEFAULT 0,fee INTEGER,UNIQUE(day,author),UNIQUE(day,account_key))""",
        """CREATE INDEX IF NOT EXISTS leaderboard ON social_day(day,board,ranking,amount)""",
        """CREATE TABLE IF NOT EXISTS social_marks(item TEXT,who TEXT,kind TEXT,PRIMARY KEY(item,who,kind))""",
        """CREATE TABLE IF NOT EXISTS social_comments(id INTEGER PRIMARY KEY AUTOINCREMENT,item TEXT,
            who TEXT,body TEXT,created INTEGER)""",
        """CREATE INDEX IF NOT EXISTS by_post ON social_comments(item,id)""",
        """CREATE INDEX IF NOT EXISTS saved_by_user ON social_marks(who,kind,item)""",
        """CREATE TABLE IF NOT EXISTS social_revision(id INTEGER PRIMARY KEY CHECK(id=1),rev INTEGER NOT NULL)""",
        """INSERT OR IGNORE INTO social_revision VALUES(1,0)""",
        """CREATE TRIGGER IF NOT EXISTS drop_post AFTER DELETE ON social_day BEGIN
            DELETE FROM social_comments WHERE item='d'||OLD.id;
            DELETE FROM social_marks WHERE item='d'||OLD.id; END""",
        """CREATE TRIGGER IF NOT EXISTS drop_script AFTER DELETE ON community_pine BEGIN
            DELETE FROM social_comments WHERE item='s'||OLD.id;
            DELETE FROM social_marks WHERE item='s'||OLD.id; END"""
    ):
        db.execute(stmt)

    import community_extra
    community_extra.schema(db)
    import community_studio
    community_studio.schema(db)
    import private_calendar
    private_calendar.schema(db)
    # A committed change invalidates the public ranking in every worker, even
    # when a share is withdrawn, made private or its author is suspended.
    for table in ('social_day', 'access_state', 'users'):
        for operation in ('INSERT','UPDATE','DELETE'):
            db.execute(f"""CREATE TRIGGER IF NOT EXISTS rank_rev_{table}_{operation}
                AFTER {operation} ON {table} BEGIN
                UPDATE social_revision SET rev=rev+1 WHERE id=1; END""")


# Only public IDs and authors, never viewer-specific flags or P&L payloads.
_rank_cache = {}

def public_ranking(db, day, board, enabled):
    revision = db.execute("SELECT rev FROM social_revision WHERE id=1").fetchone()[0]
    key = (db_path, day, revision)
    now = time.monotonic()
    entry = _rank_cache.get(board)
    if entry and entry[0] == key and now < entry[1]:
        return entry[2]
    rows = tuple(db.execute("""SELECT id,author FROM social_day WHERE day=? AND public=1
        AND ranking=1 AND board=? AND amount>0 AND ccy='USD' AND author IN (""" + enabled +
        ") ORDER BY amount DESC,updated,id", (day,board)))
    _rank_cache[board] = (key,now+20,rows)
    return rows


def community_social(db, now, who, data=None):
    # A single explicit request changes at most one object. No automatic publishing.
    try:
        if data is None:
            data = json.loads(request.get_data())
        json.dumps(data,ensure_ascii=False).encode()
    except (ValueError,RecursionError):
        return reply('FORMAT',400)
    if type(data) is not dict: return reply('FORMAT',400)
    def result(**body):
        return reply(json.dumps(body,ensure_ascii=False,separators=(',',':')))
    def text_ok(v,limit):
        return type(v) is str and len(v)<=limit and not re.search(r'[\x00-\x1f\x7f-\x9f\u202a-\u202e\u2066-\u2069]',v)
    day=social_day(now)
    op=data.get('op')
    if ((op in ('post','edit','comment') and data.get('photo','')!='') or
            (op=='comment' and data.get('photos',[])!=[]) or
            (isinstance(op,str) and op.startswith('hub-') and (data.get('photos') or data.get('photo')))):
        return reply('FORMAT',400)
    import community_extra as extra
    extra.bind(db,who)
    enabled=extra.ENABLED
    if db.execute("SELECT 1 FROM social_muted WHERE name=?",(who,)).fetchone():
        return reply('DENIED',403)
    if op == 'privateCalendar':
        import private_calendar
        return private_calendar.handle(db, now, who, data, reply)
    import community_studio as studio
    if op=='forgetStats':
        db.execute("DELETE FROM community_history WHERE author=?",(who,))
        return result(ok=True)
    if op=='edit' or op=='post' and ('card' in data or 'quote' in data):
        return studio.write_note(db,now,who,data,day,reply)
    if op in ('scriptInfo','used','rate','requestAccess','decline'):
        return studio.indicator_action(db,now,who,data,day,reply)
    if op in ('react','pinReply') or op in ('comment','comments') and data.get('studio') is True:
        return studio.discussion(db,now,who,data,day,reply)
    if op in ('post','pin','remove','profile','seen','unread','watch','hide','view','report','block',
              'silence','moderate','visibility'):
        return extra.actions(db,now,who,data,day,reply)
    def exists(user):
        return text_ok(user,32) and db.execute(enabled+" AND name=?",(user,)).fetchone()
    if op=='follow':
        to=data.get('author')
        if not exists(to) or to==who or type(data.get('on')) is not bool: return reply('FORMAT',400)
        if data['on']:
            if db.execute("INSERT OR IGNORE INTO follows VALUES(?,?)",(who,to)).rowcount:
                extra.notify(db,to,who,'follow','',now)
        else: db.execute("DELETE FROM follows WHERE who=? AND author=?",(who,to))
        return result(ok=True)
    if op=='withdraw':
        if type(data.get('id')) is not int or not 0<data['id']<2**63: return reply('FORMAT',400)
        if db.execute("DELETE FROM social_day WHERE author=? AND day=? AND id=?",(who,day,data['id'])).rowcount:
            db.execute("DELETE FROM community_history WHERE author=? AND day=?",(who,day))
        return result(ok=True)
    if op=='publish':
        data=data.copy()
        retain=data.pop('history',False)
        if type(retain) is not bool:return reply('FORMAT',400)
        if set(data) != {'op','origin','board','key','amount','ccy','asOf','day','alias','note','public','rank'}:
            return reply('FORMAT',400)
        provider,board,k=data['origin'],data['board'],data['key']
        amount,ccy,stamp=data['amount'],data['ccy'],data['asOf']
        if (provider not in ('Tradovate','Rithmic','Hyperprop','Demo') or board not in ('eval','live','demo') or
            (provider=='Demo') != (board=='demo') or type(k) is not str or not re.fullmatch('[0-9a-f]{64}',k)
            or type(amount) is not int or abs(amount)>10**16 or type(ccy) is not str or not re.fullmatch('[A-Z]{3}',ccy)
            or type(stamp) is not int or not text_ok(data['alias'],30) or not text_ok(data['note'],100)
            or type(data['public']) is not bool or type(data['rank']) is not bool or type(data['day']) is not str):
            return reply('FORMAT',400)
        if not (now-86400<=stamp<=now+180 and data['day'] in ('',day) and social_day(stamp)==day):
            return reply('STALE',422)
        if data['rank'] and (not data['public'] or amount<=0 or ccy!='USD' or board=='demo'):
            return reply('INELIGIBLE',400)
        if retain and (not data['public'] or ccy!='USD' or board=='demo'):
            return reply('INELIGIBLE',400)
        # account_key is only a deduplication hint, never proof of ownership.
        if db.execute("SELECT 1 FROM social_day WHERE day=? AND account_key=? AND author!=?",(day,k,who)).fetchone():
            return reply('DUPLICATE',409)
        db.execute("DELETE FROM social_day WHERE day=? AND author=? AND account_key<>?",(day,who,k))
        db.execute("""INSERT INTO social_day(day,author,origin,account_key,board,amount,ccy,snapshot,reported_day,alias,note,public,ranking,updated)
          VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(day,author) DO UPDATE SET
          board=excluded.board,origin=excluded.origin,amount=excluded.amount,ccy=excluded.ccy,snapshot=excluded.snapshot,
          reported_day=excluded.reported_day,alias=excluded.alias,note=excluded.note,public=excluded.public,
          ranking=excluded.ranking,updated=excluded.updated,verified=0,fee=NULL""",
          (day,who,provider,k,board,amount,ccy,stamp,data['day'],data['alias'].strip(),data['note'].strip(),data['public'],data['rank'],now))
        db.execute("DELETE FROM community_history WHERE author=? AND day=?",(who,day))
        if retain:
            db.execute("INSERT INTO community_history VALUES(?,?,?,?,?)",(day,who,k,board,amount))
        db.execute("DELETE FROM social_day WHERE day<?",(day,))
        return result(ok=True)
    visible="(public=1 OR author=? OR author IN (SELECT author FROM follows WHERE who=?))"
    if op in ('like','save','comment','comments'):
        key=data.get('item')
        author=extra.owner_of(db,key,day)
        if not author: return reply('UNKNOWN',404)
        if op in ('like','save'):
            if type(data.get('on')) is not bool: return reply('FORMAT',400)
            if data['on']:
                added=db.execute("INSERT OR IGNORE INTO social_marks VALUES(?,?,?)",(key,who,op)).rowcount
                if added and op=='like': extra.notify(db,author,who,'like',key,now)
            else: db.execute("DELETE FROM social_marks WHERE item=? AND who=? AND kind=?",(key,who,op))
            return result(ok=True)
        if op=='comment':
            body=data.get('body')
            if not text_ok(body,200) or not body.strip(): return reply('FORMAT',400)
            db.execute('INSERT INTO social_comments(item,who,body,created) VALUES(?,?,?,?)',(key,who,body.strip(),now))
            extra.notify(db,author,who,'comment',key,now)
        return result(comments=[dict(author=a,body=b,stamp=t,id=i) for a,b,t,i in db.execute(
            "SELECT who,body,created,id FROM social_comments WHERE item=? AND who IN ("+enabled+") ORDER BY id DESC LIMIT 50",(key,))])
    if op!='read': return reply('FORMAT',400)
    page=data.get('page','home')
    query=data.get('query','')
    board=data.get('board','eval')
    only=data.get('only',False)
    mode=data.get('filter','all')
    offset=data.get('offset',0)
    extended=data.get('studio') is True and data.get('phase')==1
    symbol=data.get('symbol','') if extended else ''
    period=data.get('period','') if extended else ''
    ago=data.get('ago',0) if extended else 0
    extra_modes=('reviews','journal','charts','rated','creator') if extended else ()
    if (not text_ok(symbol,40) or period not in ('','week','month','stable','streak','reviews')
        or period and page!='rank' or type(ago) is not int or not 0<=ago<=52):
        return reply('FORMAT',400)
    if (not text_ok(query,64) or page not in ('home','following','rank','scripts','profile','saved','search','admin','blocked','inbox','item','fans')
        or mode not in ('all','following','scripts','pnl','popular','people','saved','handled','liked','photos','notes','recommended')+extra_modes
        or type(only) is not bool or board not in ('eval','live') or type(offset) is not int or not 0<=offset<=100000):
        return reply('FORMAT',400)
    user=data.get('author') or who
    if page=='admin' and not extra.admin(who): return reply('DENIED',403)
    if page=='inbox' and query and query not in extra.KINDS: return reply('FORMAT',400)
    if page=='item' and not re.fullmatch(extra.ITEM,query): return reply('FORMAT',400)
    if not exists(user): return reply('UNKNOWN',404)
    # An absent limit means a 2.0 client which advances by 30.
    limit = data.get('limit',30)
    if type(limit) is not int or limit not in (20,30):
        return reply('FORMAT',400)
    return social_page(db, now, who, user, day, board, page, mode, query, only, offset, limit, enabled, visible, data.get("phase")==1,
                       extended,symbol,period,ago)



def placeholders(items):
    return ','.join('?' for _ in items)


def social_page(db, now, who, user, day, board, page, mode, query, only, offset, limit, enabled, visible, modern,
                extended=False, symbol='', period='', ago=0):
    import community_extra as extra
    import community_studio as studio
    # Rank before filtering to preserve the member's position in the global board.
    following = {a for a, in db.execute("SELECT author FROM follows WHERE who=?", (who,))}
    hidden = {a for a, in db.execute("SELECT target FROM social_blocks WHERE who=? UNION SELECT who FROM social_blocks WHERE target=?",(who,who))}
    ranking = public_ranking(db, day, board, extra.GLOBAL_USERS)
    if hidden:
        ranking = tuple(row for row in ranking if row[1] not in hidden)
    top = [('d',i,a,'','',0,False,n) for n,(i,a) in enumerate(ranking[:5],1)]
    if page in ('inbox','admin','blocked','fans') or mode=='people':
        feed=[]
    elif page=='rank' and period and period!='reviews':
        feed=[]
    elif page == 'rank' and not period:
        import itertools
        rows = (('d',i,a,'','',0,False,n) for n,(i,a) in enumerate(ranking,1)
                if not only or a in following)
        feed = list(itertools.islice(rows,offset,offset+limit+1))
    else:
        args=[who,who,now,day,who,who]
        filt=" AND kind||id NOT IN (SELECT item FROM social_hidden WHERE who=viewer())"
        if page=='item':
            filt+=" AND kind||id=?"
            args.append(query)
        if mode in ('reviews','journal','charts') or period=='reviews':
            filt+=" AND kind='n' AND id IN (SELECT post FROM note_details WHERE kind=?)"
            args.append('chart' if mode=='charts' else 'review')
        if mode=='journal':filt+=" AND author=viewer()"
        if mode=='creator':filt+=" AND kind='s' AND author=viewer()"
        if period=='reviews':
            start,end=studio.interval(day,period,ago)
            from zoneinfo import ZoneInfo
            from datetime import timedelta
            zone=ZoneInfo("America/Chicago")
            args.extend(int((datetime.fromisoformat(d).replace(tzinfo=zone)-timedelta(hours=7)).timestamp()) for d in (start,end))
            filt+=" AND stamp>=? AND stamp<? AND id IN (SELECT id FROM social_notes WHERE visibility='public')"
        if symbol:
            filt+=""" AND ((kind='n' AND (id IN (SELECT post FROM note_details WHERE symbol=?) OR
                    id IN (SELECT id FROM social_notes WHERE instr(','||upper(topics)||',',','||?||',')>0)))
                    OR (kind='s' AND id IN (SELECT script FROM indicator_info WHERE instr(','||symbols||',',','||?||',')>0)))"""
            args.extend([symbol.lstrip('@').upper()]*3)
        if not modern: filt+=" AND kind!='n'"
        if mode=='liked': filt+=" AND kind||id IN (SELECT item FROM social_marks WHERE who=viewer() AND kind='like')"
        if mode=='notes': filt+=" AND kind='n'"
        if mode=='photos': filt+=" AND kind='n' AND id IN (SELECT post FROM social_media WHERE post IS NOT NULL)"

        if page=='profile' and mode!='liked': filt+=" AND author=?";args.append(user)
        if page=='following' or only: filt+=" AND author IN (SELECT author FROM follows WHERE who=?)";args.append(who)
        if page=='saved': filt+=" AND kind||id IN (SELECT item FROM social_marks WHERE who=? AND kind='save')";args.append(who)
        if page=='scripts' or mode=='scripts':filt+=" AND kind='s'"
        if mode=='pnl':filt+=" AND kind='d'"
        order="stamp DESC,id DESC,kind"
        if mode=='popular':
            order="(SELECT count(*) FROM social_marks m WHERE m.item=feed.kind||feed.id AND m.kind='like') DESC,"+order
        if page=='profile':
            order="(kind='n' AND id IN (SELECT id FROM social_notes WHERE pinned=1)) DESC,"+order
        elif mode=='recommended':
            order="(author IN (SELECT author FROM follows WHERE who=viewer()) OR (kind='n' AND EXISTS (SELECT 1 FROM social_topics WHERE who=viewer() AND instr(lower(title),lower(topic))>0))) DESC,"+order
        if extended and (mode in ('popular','recommended') or period=='reviews'):
            score="""(coalesce((SELECT sum(CASE WHEN m.kind='save' THEN 3 ELSE 1 END) FROM social_marks m
                WHERE m.item=feed.kind||feed.id AND m.who<>feed.author),0)+
                2*(SELECT count(DISTINCT c.who) FROM social_comments c WHERE c.item=feed.kind||feed.id AND c.who<>feed.author))"""
            if period!='reviews':
                score+="*1.0/(1+max(0,?-stamp)/86400.0)"
                # Append the time parameter after optional search placeholders below.
            if mode=='recommended':
                score+="""+5*(author IN (SELECT author FROM follows WHERE who=viewer()))
                    +4*EXISTS(SELECT 1 FROM social_topics WHERE who=viewer() AND instr(lower(title),lower(topic))>0)"""
            order=score+" DESC,stamp DESC,id DESC,kind"
        if mode=='rated':
            order="(SELECT (sum(score)+9.0)/(count(*)+3) FROM indicator_votes WHERE script=feed.id) DESC,"+order
        if query and page!='item':
            filt+=" AND (instr(lower(author),lower(?)) OR instr(lower(title),lower(?)) OR author IN (SELECT name FROM social_profiles WHERE instr(lower(nick),lower(?))))"
            args.extend([query,query,query])
            if extended:
                filt=filt[:-1]+""" OR (kind='s' AND id IN (SELECT script FROM indicator_info WHERE EXISTS (SELECT 1 FROM json_each(details) WHERE instr(lower(value),lower(?)))))
                    OR (kind='n' AND id IN (SELECT post FROM note_details WHERE instr(lower(symbol),lower(?))
                    OR instr(lower(json_extract(card,'$.strategy')),lower(?)))))"""
                args.extend([query,query,query])
        if extended and mode in ('popular','recommended') and period!='reviews':args.append(now)
        sql="""SELECT *,0 FROM (
            SELECT 's' kind,id,owner author,title,access,created stamp,access!='invite' OR owner=? OR EXISTS(
                SELECT 1 FROM pine_members WHERE script=community_pine.id AND username=? AND (expires=0 OR expires>?)) allowed
                FROM community_pine
            UNION ALL SELECT 'd',id,author,note,'',updated,0 FROM social_day WHERE day=? AND """+visible+"""
            UNION ALL SELECT 'n',id,author,body||' '||topics,'',created,0 FROM social_notes WHERE """+extra.NOTE_VISIBLE+"""
            ) AS feed WHERE EXISTS ("""+enabled+" AND name=feed.author)"+filt+" ORDER BY "+order+" LIMIT ? OFFSET ?"
        feed = list(db.execute(sql,(*args,limit+1,offset)))
    more = len(feed)>limit
    feed = feed[:limit]
    mine = db.execute("SELECT id FROM social_day WHERE day=? AND author=?", (day,who)).fetchone()
    personal = [('d',mine[0],who,'','',0,False,0)] if mine else []
    rows = feed + top + personal
    # One bounded group per type, including the sidebar and the user's own entry.
    keys = sorted({kind+str(i) for kind,i,*_ in rows})
    ids = sorted({i for kind,i,*_ in rows if kind=='d'})
    stats, comments, daily = {}, {}, {}
    if keys:
        marks = placeholders(keys)
        stats = {key:(count,bool(liked),bool(saved)) for key,count,liked,saved in db.execute(
            f"""SELECT item,sum(kind='like'),max(who=? AND kind='like'),max(who=? AND kind='save')
                FROM social_marks WHERE item IN ({marks}) GROUP BY item""",(who,who,*keys))}
        comments = dict(db.execute(f"SELECT item,count(*) FROM social_comments WHERE item IN ({marks}) GROUP BY item",keys))
    if ids:
        for i,provider,category,n,unit,stamp,reported,alias,note,pub,rank,t,verified,fee in db.execute(
            f"""SELECT id,origin,board,amount,ccy,snapshot,reported_day,alias,note,public,ranking,updated,verified,fee
                FROM social_day WHERE day=? AND id IN ({placeholders(ids)}) AND {visible}""",(day,*ids,who,who)):
            daily[i]=dict(origin=provider,board=category,amount=n,ccy=unit,asOf=stamp,day=reported,alias=alias,
                note=note,public=bool(pub),rank=bool(rank),stamp=t,verified=bool(verified),fee=fee)
    notes = {}
    note_ids = [i for kind,i,*_ in rows if kind=='n']
    if note_ids:
        marks = placeholders(note_ids)
        for i,body,tags,visibility,pinned in db.execute(
                f"SELECT id,body,topics,visibility,pinned FROM social_notes WHERE id IN ({marks})",note_ids):
            notes[i]=dict(body=body,topics=tags.split(',') if tags else [],visibility=visibility,pinned=bool(pinned),photos=[])
        for i,photo in db.execute(f"SELECT post,id FROM social_media WHERE post IN ({marks}) ORDER BY position",note_ids):
            notes[i]['photos'].append(photo)
    def post(row):
        kind,i,author,title,access,stamp,allowed,place=row
        key=kind+str(i)
        likes,liked,saved=stats.get(key,(0,False,False))
        fields = dict(daily[i],place=place) if kind=='d' else dict(title=title,access=access,stamp=stamp,allowed=bool(allowed))
        if kind=='n': fields=dict(notes[i],stamp=stamp)
        return dict(item=key,author=author,following=author in following,likes=likes,liked=liked,
                    saved=saved,replies=comments.get(key,0),**fields)
    if page=='search' and query:
        names = [n for n, in db.execute(enabled+""" AND (instr(name,lower(?))>0
            OR name IN (SELECT name FROM social_profiles WHERE instr(lower(nick),lower(?))))
            ORDER BY name=lower(?) DESC,name LIMIT 25""",(query,query,query))]
    elif page=='fans':
        names = [n for n, in db.execute(enabled+" AND name IN (SELECT who FROM follows WHERE author=?) ORDER BY name LIMIT 60",(user,))]
    elif page=='following':
        names = [n for n, in db.execute(enabled+" AND name IN (SELECT author FROM follows WHERE who=?) ORDER BY name LIMIT 60",(user,))]
    else:
        names = [n for n, in db.execute("SELECT owner FROM community_pine WHERE EXISTS ("+enabled+
            " AND name=community_pine.owner) AND owner!=? AND owner NOT IN (SELECT author FROM follows WHERE who=?) GROUP BY owner ORDER BY count(*) DESC,owner LIMIT 5",(who,who))]
    members = sorted({who,user,*names})
    profiles = {n:dict(name=n,following=n in following,followers=followers,follows=follows,scripts=scripts)
        for n,followers,follows,scripts in db.execute(f"""SELECT u.name,
            (SELECT count(*) FROM follows WHERE author=u.name),
            (SELECT count(*) FROM follows WHERE who=u.name),
            (SELECT count(*) FROM community_pine WHERE owner=u.name)
            FROM users u WHERE u.name IN ({placeholders(members)})""",members)}
    result=dict(me=profiles[who],profile=profiles[user],people=[profiles[n] for n in names],
        posts=list(map(post,feed)),more=more,top=list(map(post,top)),
        mine=post(personal[0]) if mine else None,day=day,limit=limit)
    if modern: extra.page_fields(db,who,page,offset,limit,result,members,keys,mode,query)
    if extended:
        studio.decorate(db,who,day,board,page,user,mode,period,ago,result)
        if period and period!='reviews':
            start,end=studio.interval(day,period,ago)
            result['stats']['rows'],result['more']=studio.standings(db,who,board,start,end,period,only,offset,limit)
    return reply(json.dumps(result,ensure_ascii=False,separators=(',',':')))


# BEGIN UNITRADING CME CALENDAR V1
# Public, fixed file only. No database session, cloud login, product query or upstream I/O.
@app.post(prefix+'cme-calendar')
def cme_calendar_v1():
    def packet(body, status=200):
        response = Response(body, status=status, content_type='application/octet-stream')
        response.headers['Cache-Control'] = 'no-store'
        response.headers['X-Content-Type-Options'] = 'nosniff'
        return response

    if request.content_length not in (None, 0, 64):
        return packet(b'FORMAT', 400)
    revision = request.stream.read(65)
    if revision and not re.fullmatch(b'[0-9a-f]{64}', revision):
        return packet(b'FORMAT', 400)
    try:
        with open('/var/lib/unitrading-cme/active.bin', 'rb') as f:
            header = f.read(65)
            size = os.fstat(f.fileno()).st_size
            if not re.fullmatch(b'[0-9a-f]{64}\n', header) or not 85 < size <= 2097152:
                return packet(b'UNAVAILABLE', 503)
            if revision == header[:64]:
                return packet(b'SAME')
            data = f.read(size - 65)
            if len(data) != size - 65 or not data.startswith(b'\x1f\x8b'):
                return packet(b'UNAVAILABLE', 503)
            return packet(header + data)
    except OSError:
        return packet(b'UNAVAILABLE', 503)
# END UNITRADING CME CALENDAR V1


@app.post(prefix+'<action>')
def handle(action):
    now = int(time.time())
    ip = request.headers.get('X-UT-IP') or request.remote_addr
    # Browsing, refreshing and filtering should not exhaust the login/layout budget.
    social = action == 'pine-social'
    media = action=='pine-media'
    if media: ip = 'media:' + (ip or '')
    social_data = None
    reading = False
    if social:
        import community_extra
        ip = 'social:' + (ip or '')
        if (request.content_length or 0)>16384:
            return reply('SIZE',413)
        raw = request.get_data()
        if len(raw)>16384:
            return reply('SIZE',413)
        try:
            social_data=json.loads(raw)
        except (ValueError,RecursionError):
            pass
        reading=type(social_data) is dict and social_data.get('op') in ('read','comments','unread')
    # Admit reads before opening SQLite. Authentication, mutations, and binary
    # transfers never wait for a feed slot. Multiple WSGI processes run independently.
    slots = community_extra.READ_SLOTS if reading else nullcontext()
    with slots, closing(connect()) as db, db:
        db.execute('DELETE FROM limits WHERE reset<=?',(now,))
        db.execute('INSERT INTO limits VALUES(?,?,1) ON CONFLICT(ip) DO UPDATE SET n=n+1',(ip,now+60))
        if db.execute('SELECT n FROM limits WHERE ip=?',(ip,)).fetchone()[0]>(240 if media else 90 if social else 20):
            return reply('RATE',429)
        db.execute('DELETE FROM sessions WHERE expiry<=?',(now,))
        if social:
            token = request.headers.get('Authorization','').removeprefix('Bearer ')
            db.execute('UPDATE devices SET last_seen=? WHERE sid=? AND last_seen<?',
                       (now,digest(token),now-60))
        db.commit()
        if action in ('drawing-templates','subaccount-aliases'):
            if len(request.get_data())>128*1024: return reply('SIZE',413)
        elif action in PINE_OPS:
            if len(request.get_data()) > (6*1024*1024 if action=='pine-seal' else 2*1024*1024 if action=='pine-publish' else 4096):
                return reply('SIZE',413)
        elif not (social or media) and not action.startswith('layout-') and (request.content_length or 0)>4096: return reply('SIZE',413)
        if action=='register':
            return reply('CLOSED',403)
        if action in ('login','activate'):
            return authenticate(db,action,now)
        # Read the request before locking so a slow uploader cannot stall revocation.
        if action.startswith('layout-') or media:
            request.get_data()
        sid=digest(request.headers.get('Authorization','').removeprefix('Bearer '))
        # Classify and dispatch the same parsed object. Do not upgrade a
        # deferred reader into a writer while building a large response.
        reading = reading or (media and request.get_data().startswith(b'{'))
        db.execute('BEGIN' if reading else 'BEGIN IMMEDIATE')
        row=db.execute("""SELECT name,until FROM users JOIN sessions USING(name)
            LEFT JOIN access_state USING(name) WHERE id=? AND expiry>?
            AND NOT coalesce(disabled,0) AND NOT coalesce(pending,0)""",(sid,now)).fetchone()
        if not row: return reply('INVALID',401)
        owner,end=row
        if media:
            import community_media
            return community_media.send(db,request.get_data(),owner,now,db_path,reply)
        if not social:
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
        if action=='pine-social':
            return community_social(db,now,owner,social_data)
        if action in PINE_OPS:
            return pine(db,action,now,owner,sid)
        if action in ('devices','device-revoke'):
            return devices(db,action,owner,sid)
        if action.startswith('layout-'):
            return layouts(db,action,now,owner)
        return reply('UNKNOWN',404)

def manage(args):
    init()
    if args==['media-cleanup']:
        import community_media
        with closing(connect()) as db, db:
            community_media.cleanup(db,db_path,int(time.time()))
        return
    if args==['pine-init']:
        pine_provision()
        return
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
