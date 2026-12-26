"""Phase-one social operations. All writes use the authenticated caller's transaction."""
import json
import os
import re
from threading import BoundedSemaphore

# Small, process-local admission limit for feed requests in threaded WSGI.
# No cross-worker mutex and no waiting on the request body or image I/O.
READ_SLOTS = BoundedSemaphore(2)

GLOBAL_USERS = """SELECT name FROM users LEFT JOIN access_state USING(name)
    WHERE NOT coalesce(disabled,0) AND NOT coalesce(pending,0)
    AND name NOT IN (SELECT name FROM social_muted)"""
ENABLED = GLOBAL_USERS + """ AND name NOT IN (
    SELECT target FROM social_blocks WHERE who=viewer()
    UNION ALL SELECT who FROM social_blocks WHERE target=viewer())"""
NOTE_VISIBLE = """removed=0 AND (author=viewer() OR visibility='public' OR
    (visibility='followers' AND author IN (SELECT author FROM follows WHERE who=viewer())))"""
ITEM = r'[dsn][1-9][0-9]{0,17}'
KINDS = ('like','comment','follow','script','system')


def schema(db):
    for sql in (
        """CREATE TABLE IF NOT EXISTS social_notes(
           id INTEGER PRIMARY KEY AUTOINCREMENT,author TEXT NOT NULL,body TEXT NOT NULL,topics TEXT NOT NULL,
           visibility TEXT NOT NULL,created INTEGER NOT NULL,pinned INTEGER DEFAULT 0,removed INTEGER DEFAULT 0)""",
        "CREATE INDEX IF NOT EXISTS notes_new ON social_notes(removed,created DESC,id DESC)",
        "CREATE INDEX IF NOT EXISTS notes_owner ON social_notes(author,created DESC)",
        """CREATE TABLE IF NOT EXISTS social_profiles(name TEXT PRIMARY KEY,nick TEXT,bio TEXT,symbols TEXT,style TEXT)""",
        """CREATE TABLE IF NOT EXISTS social_media(id TEXT PRIMARY KEY,owner TEXT,created INTEGER,post INTEGER,slot TEXT,
           position INTEGER DEFAULT 0)""",
        "CREATE INDEX IF NOT EXISTS owned_media ON social_media(owner,created)",
        "CREATE INDEX IF NOT EXISTS note_photos ON social_media(post,position)",
        "CREATE TABLE IF NOT EXISTS social_blocks(who TEXT,target TEXT,PRIMARY KEY(who,target))",
        "CREATE INDEX IF NOT EXISTS blocked_by ON social_blocks(target,who)",
        "CREATE TABLE IF NOT EXISTS social_muted(name TEXT PRIMARY KEY)",
        "CREATE TABLE IF NOT EXISTS social_hidden(who TEXT,item TEXT,PRIMARY KEY(who,item))",
        "CREATE TABLE IF NOT EXISTS social_topics(who TEXT,topic TEXT,PRIMARY KEY(who,topic))",
        """CREATE TABLE IF NOT EXISTS social_notifications(id INTEGER PRIMARY KEY AUTOINCREMENT,
           recipient TEXT, actor TEXT,kind TEXT,item TEXT,stamp INTEGER,seen INTEGER DEFAULT 0)""",
        "CREATE INDEX IF NOT EXISTS hidden_by_item ON social_hidden(item)",
        "CREATE INDEX IF NOT EXISTS notices_by_item ON social_notifications(item)",
        "CREATE INDEX IF NOT EXISTS unread_by_user ON social_notifications(recipient,seen,id)",
        "CREATE INDEX IF NOT EXISTS inbox_by_user ON social_notifications(recipient,id DESC)",
        "CREATE TABLE IF NOT EXISTS social_silence(who TEXT,kind TEXT,PRIMARY KEY(who,kind))",
        """CREATE TABLE IF NOT EXISTS social_reports(id INTEGER PRIMARY KEY AUTOINCREMENT, reporter TEXT,
           target TEXT, item TEXT, reason TEXT, stamp INTEGER, decision TEXT DEFAULT '', moderator TEXT,
           UNIQUE(reporter,item))""",
        "CREATE TABLE IF NOT EXISTS social_views(item TEXT,who TEXT,PRIMARY KEY(item,who))",
        """CREATE TRIGGER IF NOT EXISTS new_script_alert AFTER INSERT ON community_pine BEGIN
           INSERT INTO social_notifications(recipient,actor,kind,item,stamp)
           SELECT who,NEW.owner,'script','s'||NEW.id,NEW.created FROM follows f WHERE author=NEW.owner
           AND NOT EXISTS(SELECT 1 FROM social_silence WHERE who=f.who AND kind='script'); END""",
    ):
        db.execute(sql)
    for op in ('INSERT','DELETE'):
        db.execute(f"""CREATE TRIGGER IF NOT EXISTS invalidate_mute_{op} AFTER {op} ON social_muted
            BEGIN UPDATE social_revision SET rev=rev+1 WHERE id=1; END""")
    for table,prefix in (('social_notes','n'),('social_day','d'),('community_pine','s')):
        db.execute(f"""CREATE TRIGGER IF NOT EXISTS clean_{prefix}_social AFTER DELETE ON {table} BEGIN
          DELETE FROM social_marks WHERE item='{prefix}'||OLD.id;
          DELETE FROM social_comments WHERE item='{prefix}'||OLD.id;
          DELETE FROM social_hidden WHERE item='{prefix}'||OLD.id;
          DELETE FROM social_notifications WHERE item='{prefix}'||OLD.id;
          DELETE FROM social_views WHERE item='{prefix}'||OLD.id;
          END""")


def bind(db,who):
    db.create_function('viewer',0,lambda:who,deterministic=True)


def admin(who):
    return who in os.environ.get('UT_SOCIAL_ADMINS','').split(',')


def notify(db,recipient,actor,kind,item,now):
    if actor==recipient:
        return
    db.execute("""INSERT INTO social_notifications(recipient,actor,kind,item,stamp)
        SELECT ?,?,?,?,? WHERE NOT EXISTS(SELECT 1 FROM social_silence WHERE who=? AND kind=?)""",
        (recipient,actor,kind,item,now,recipient,kind))


def unread(db,who):
    return db.execute("SELECT count(*) FROM social_notifications WHERE recipient=? AND seen=0 AND EXISTS ("+ENABLED+" AND name=social_notifications.actor)",
                      (who,)).fetchone()[0]


def owner_of(db,key,day):
    if not isinstance(key,str) or not re.fullmatch(ITEM,key):
        return None
    i=int(key[1:])
    if key[0]=='n':
        row=db.execute("SELECT author FROM social_notes WHERE id=? AND "+NOTE_VISIBLE,(i,)).fetchone()
    elif key[0]=='s':
        row=db.execute("SELECT owner FROM community_pine WHERE id=?",(i,)).fetchone()
    else:
        row=db.execute("""SELECT author FROM social_day WHERE id=? AND day=? AND (public=1 OR
            author=viewer() OR author IN (SELECT author FROM follows WHERE who=viewer()))""",(i,day)).fetchone()
    if row and db.execute(ENABLED+" AND name=?",row).fetchone():
        return row[0]


def valid_text(value,length):
    return isinstance(value,str) and len(value)<=length and not re.search(
        r'[\x00-\x09\x0b-\x1f\x7f-\x9f\u202a-\u202e\u2066-\u2069]',value)


def media_ready(db,who,ids):
    return (isinstance(ids,list) and len(ids)<=4 and all(isinstance(i,str) and
            re.fullmatch('[a-f0-9]{32}',i) for i in ids) and len(set(ids))==len(ids) and
            all(db.execute("SELECT 1 FROM social_media WHERE id=? AND owner=? AND post IS NULL AND slot IS NULL",
                           (i,who)).fetchone() for i in ids))


def actions(db,now,who,data,day,reply):
    def send(**payload):
        return reply(json.dumps(dict(ok=True,**payload),ensure_ascii=False,separators=(',',':')))
    def bad():
        return reply('FORMAT',400)
    op=data.get('op')
    if op=='unread':
        return send(unread=unread(db,who))
    if op=='seen':
        i=data.get('id',0)
        if type(i) is not int or not 0<=i<2**63: return bad()
        db.execute("UPDATE social_notifications SET seen=1 WHERE recipient=? AND seen=0 AND (?=0 OR id=?)",(who,i,i))
        return send()
    if op=='silence':
        kind,on=data.get('kind'),data.get('on')
        if kind not in KINDS or type(on) is not bool: return bad()
        db.execute("INSERT OR IGNORE INTO social_silence VALUES(?,?)" if on else
                   "DELETE FROM social_silence WHERE who=? AND kind=?",(who,kind))
        return send()
    if op=='block':
        user,on=data.get('author'),data.get('on')
        if not isinstance(user,str) or user==who or type(on) is not bool: return bad()
        if on:
            if not db.execute(GLOBAL_USERS+" AND name=?",(user,)).fetchone(): return bad()
            db.execute("INSERT OR IGNORE INTO social_blocks VALUES(?,?)",(who,user))
            db.execute("DELETE FROM follows WHERE (who=? AND author=?) OR (author=? AND who=?)",(who,user,who,user))
        else:
            db.execute("DELETE FROM social_blocks WHERE who=? AND target=?",(who,user))
        return send()
    if op=='watch':
        topic,on=data.get('topic'),data.get('on')
        if not valid_text(topic,20) or not topic.strip() or type(on) is not bool: return bad()
        db.execute("INSERT OR IGNORE INTO social_topics VALUES(?,?)" if on else
                   "DELETE FROM social_topics WHERE who=? AND topic=?",(who,topic))
        return send()
    if op=='profile':
        fields=[data.get(k,'') for k in ('nick','bio','symbols','style')]
        if not all(valid_text(v,l) for v,l in zip(fields,(24,140,60,60))): return bad()
        uploads=[data[k] for k in ('avatar','cover') if data.get(k)]
        if not media_ready(db,who,uploads): return bad()
        for k in ('avatar','cover'):
            if k in data:
                db.execute("UPDATE social_media SET slot='discard' WHERE owner=? AND slot=?",(who,k))
                if data[k]:
                    db.execute("UPDATE social_media SET slot=? WHERE id=?",(k,data[k]))
        db.execute("INSERT OR REPLACE INTO social_profiles VALUES(?,?,?,?,?)",(who,*fields))
        return send()
    if op=='post':
        body,topics,photos,privacy=(data.get('body',''),data.get('topics',[]),data.get('photos',[]),data.get('visibility'))
        if (not valid_text(body,1000) or not (body.strip() or photos) or privacy not in ('public','followers','self')
                or not isinstance(topics,list) or len(topics)>5 or not all(valid_text(t,20) and t.strip()
                and not re.search(r'[,#\s]',t) for t in topics) or not media_ready(db,who,photos)):
            return bad()
        if db.execute("SELECT count(*) FROM social_notes WHERE author=? AND created>?",(who,now-86400)).fetchone()[0]>=50:
            return reply('QUOTA',429)
        i=db.execute("INSERT INTO social_notes(author,body,topics,visibility,created) VALUES(?,?,?,?,?)",
                     (who,body.strip(),','.join(dict.fromkeys(topics)),privacy,now)).lastrowid
        db.executemany("UPDATE social_media SET post=?,position=? WHERE id=?",[(i,n,v) for n,v in enumerate(photos)])
        return send(item='n'+str(i))
    if op=='moderate':
        if not admin(who): return reply('DENIED',403)
        i,decision=data.get('id'),data.get('decision')
        if type(i) is not int or not 0<i<2**63 or decision not in ('dismiss','remove','mute','restore'):return bad()
        r=db.execute("SELECT item,target,decision FROM social_reports WHERE id=?",(i,)).fetchone()
        if not r or (r[2] and not (r[2]=='mute' and decision=='restore')): return bad()
        key,target,_=r
        if decision=='remove':
            if key[0]=='n': db.execute("UPDATE social_notes SET removed=1 WHERE id=?",(int(key[1:]),))
            elif key[0]=='c': db.execute("DELETE FROM social_comments WHERE id=?",(int(key[1:]),))
            elif key[0]=='d': db.execute("DELETE FROM social_day WHERE id=?",(int(key[1:]),))
            else: return bad()
        if decision=='mute':
            if admin(target):return bad()
            db.execute("INSERT OR IGNORE INTO social_muted VALUES(?)",(target,))
        if decision=='restore': db.execute("DELETE FROM social_muted WHERE name=?",(target,))
        db.execute("UPDATE social_reports SET decision=?,moderator=? WHERE id=?",(decision,who,i))
        notify(db,target,who,'system','',now)
        return send()
    key=data.get('item')
    if op=='hide' and data.get('on') is False and isinstance(key,str):
        db.execute("DELETE FROM social_hidden WHERE who=? AND item=?",(who,key))
        return send()
    author=owner_of(db,key,day)
    if not author:return reply('UNKNOWN',404)
    if op=='hide':
        db.execute("INSERT OR IGNORE INTO social_hidden VALUES(?,?)",(who,key))
    elif op=='view':
        db.execute("INSERT OR IGNORE INTO social_views VALUES(?,?)",(key,who))
    elif op=='report':
        reason=data.get('reason')
        if not valid_text(reason,120) or not reason.strip():return bad()
        if 'comment' in data:
            i=data['comment']
            if type(i) is not int or not 0<i<2**63:return bad()
            row=db.execute("SELECT who FROM social_comments WHERE item=? AND id=?",(key,i)).fetchone()
            if not row:return bad()
            key,author='c'+str(i),row[0]
        if author==who:return bad()
        db.execute("INSERT OR IGNORE INTO social_reports(reporter,target,item,reason,stamp) VALUES(?,?,?,?,?)",
                   (who,author,key,reason,now))
    elif op in ('remove','pin','visibility'):
        if author!=who or key[0]!='n':return reply('DENIED',403)
        i=int(key[1:])
        if op=='remove':
            db.execute("UPDATE social_media SET post=NULL,slot='discard' WHERE post=?",(i,))
            db.execute("DELETE FROM social_notes WHERE id=?",(i,))
        elif op=='visibility':
            v=data.get('visibility')
            if v not in ('public','followers','self'):return bad()
            db.execute("UPDATE social_notes SET visibility=? WHERE id=?",(v,i))
        else:
            on=data.get('on')
            if type(on) is not bool:return bad()
            if on:db.execute("UPDATE social_notes SET pinned=0 WHERE author=?",(who,))
            db.execute("UPDATE social_notes SET pinned=? WHERE id=?",(on,i))
    else:return bad()
    return send()


def page_fields(db,who,page,offset,limit,result,members,keys,mode,query):
    result.update(phase=1,admin=admin(who),unread=unread(db,who),
        muted=[k for k, in db.execute("SELECT kind FROM social_silence WHERE who=?",(who,))],
        topics=[k for k, in db.execute("SELECT topic FROM social_topics WHERE who=? ORDER BY rowid DESC LIMIT 100",(who,))])
    if page=='inbox':
        rows=db.execute("""SELECT id,actor,kind,item,stamp,seen FROM social_notifications WHERE recipient=?
            AND EXISTS ("""+ENABLED+" AND name=social_notifications.actor) AND (?='' OR kind=?) ORDER BY id DESC LIMIT ? OFFSET ?",(who,query,query,limit+1,offset)).fetchall()
        result.update(more=len(rows)>limit,messages=[dict(id=i,author=a,kind=k,item=key,stamp=t,seen=bool(s))
            for i,a,k,key,t,s in rows[:limit]])
    if page=='admin' and admin(who):
        rows=db.execute("""SELECT id,target,item,reason,stamp,decision,
              CASE substr(item,1,1)
              WHEN 'n' THEN (SELECT body FROM social_notes WHERE id=substr(item,2))
              WHEN 'c' THEN (SELECT body FROM social_comments WHERE id=substr(item,2))
              WHEN 's' THEN (SELECT title FROM community_pine WHERE id=substr(item,2))
              WHEN 'd' THEN (SELECT note FROM social_day WHERE id=substr(item,2)) END
            FROM social_reports WHERE (decision!='')=? ORDER BY id DESC LIMIT ? OFFSET ?""",
            (mode=='handled',limit+1,offset)).fetchall()
        result.update(more=len(rows)>limit,reports=[dict(id=i,author=a,item=key,reason=r,stamp=t,decision=d,body=b or '')
            for i,a,key,r,t,d,b in rows[:limit]])
    if page=='blocked':
        rows=db.execute("SELECT target FROM social_blocks WHERE who=? ORDER BY rowid DESC LIMIT ? OFFSET ?",
                        (who,limit+1,offset)).fetchall()
        result.update(more=len(rows)>limit,blocked=[r[0] for r in rows[:limit]])
    all_posts=result['posts']+result['top']
    people=sorted(set(members)|{p['author'] for p in all_posts})
    q=','.join('?' for _ in people)
    users={n:dict(name=n,nick=nick,bio=bio,symbols=symbols,style=style) for n,nick,bio,symbols,style in
           db.execute(f"SELECT * FROM social_profiles WHERE name IN ({q})",people)}
    for owner,slot,media in db.execute(f"SELECT owner,slot,id FROM social_media WHERE slot IN ('avatar','cover') AND owner IN ({q})",people):
        users.setdefault(owner,dict(name=owner))[slot]=media
    result['profiles']=users
    if keys:
        views=dict(db.execute("SELECT item,count(*) FROM social_views WHERE item IN ("+
                              ','.join('?' for _ in keys)+") GROUP BY item",keys))
        for p in all_posts:
            p['views']=views.get(p['item'],0)
