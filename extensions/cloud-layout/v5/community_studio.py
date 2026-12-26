"""Opt-in community extensions. Caller holds an authenticated SQLite transaction."""
from collections import Counter, defaultdict
from datetime import date, timedelta
import json
import re

import community_extra as social


def schema(db):
    for stmt in (
        "CREATE TABLE IF NOT EXISTS trade_images(id TEXT PRIMARY KEY,meta TEXT NOT NULL)",
        """CREATE TRIGGER IF NOT EXISTS remove_trade_images AFTER DELETE ON social_media BEGIN
            DELETE FROM trade_images WHERE id=OLD.id; END""",
        """CREATE TABLE IF NOT EXISTS note_details(
            post INTEGER PRIMARY KEY,kind TEXT,symbol TEXT,card TEXT,quote TEXT,edited INTEGER)""",
        "CREATE INDEX IF NOT EXISTS by_symbol ON note_details(symbol,kind,post)",
        "CREATE TABLE IF NOT EXISTS reply_info(id INTEGER PRIMARY KEY,parent INTEGER,photo TEXT,pinned INTEGER)",
        "CREATE UNIQUE INDEX IF NOT EXISTS by_photo ON reply_info(photo) WHERE photo!=''",
        "CREATE TABLE IF NOT EXISTS reply_likes(id INTEGER,who TEXT,PRIMARY KEY(id,who))",
        """CREATE TABLE IF NOT EXISTS indicator_info(
            script INTEGER PRIMARY KEY,details TEXT,cover TEXT,previous TEXT,symbols TEXT)""",
        "CREATE UNIQUE INDEX IF NOT EXISTS prior_script ON indicator_info(previous) WHERE previous!=''",
        "CREATE TABLE IF NOT EXISTS indicator_votes(script INTEGER,who TEXT,score INTEGER,PRIMARY KEY(script,who))",
        "CREATE TABLE IF NOT EXISTS indicator_users(script INTEGER,who TEXT,PRIMARY KEY(script,who))",
        "CREATE TABLE IF NOT EXISTS indicator_requests(script INTEGER,who TEXT,PRIMARY KEY(script,who))",
        """CREATE TABLE IF NOT EXISTS community_history(
            day TEXT,author TEXT,account_key TEXT,board TEXT,amount INTEGER,PRIMARY KEY(day,author))""",
        "CREATE INDEX IF NOT EXISTS history_board ON community_history(board,day)",
        """CREATE TRIGGER IF NOT EXISTS remove_history AFTER DELETE ON users BEGIN
            DELETE FROM community_history WHERE author=OLD.name; END""",
        """CREATE TRIGGER IF NOT EXISTS remove_note_details AFTER DELETE ON social_notes BEGIN
            DELETE FROM note_details WHERE post=OLD.id; END""",
        """CREATE TRIGGER IF NOT EXISTS remove_reply_info AFTER DELETE ON social_comments BEGIN
            UPDATE social_media SET slot='discard' WHERE id=(SELECT photo FROM reply_info WHERE id=OLD.id);
            DELETE FROM reply_likes WHERE id=OLD.id;
            DELETE FROM reply_info WHERE id=OLD.id; END""",
        """CREATE TRIGGER IF NOT EXISTS remove_indicator_info AFTER DELETE ON community_pine BEGIN
            UPDATE social_media SET slot='discard' WHERE id=(SELECT cover FROM indicator_info WHERE script=OLD.id);
            DELETE FROM indicator_info WHERE script=OLD.id;
            UPDATE indicator_info SET previous='' WHERE previous='s'||OLD.id;
            DELETE FROM indicator_users WHERE script=OLD.id;
            DELETE FROM indicator_requests WHERE script=OLD.id;
            DELETE FROM indicator_votes WHERE script=OLD.id; END""",
    ):
        db.execute(stmt)
    for op in ('INSERT','UPDATE'):
        db.execute(f"""CREATE TRIGGER IF NOT EXISTS granted_{op} AFTER {op} ON pine_members BEGIN
            DELETE FROM indicator_requests WHERE script=NEW.script AND who=NEW.username; END""")


def numbers(values, limit, divisor=1, minimum=0):
    return (type(values) is list and len(values)<=limit and len(values)%divisor==0
            and all(type(x) is int and minimum<=x<=1000 for x in values))


def valid_card(card,now):
    if type(card) is not dict:
        return False
    kind=card.get('kind','note')
    if kind=='note':
        return set(card)<= {'kind'}
    if (not isinstance(card.get('symbol'),str) or not re.fullmatch(r'[\w@./:+!-]{1,40}',card['symbol'])
            or type(card.get('seconds')) is not int or not 1<=card['seconds']<=31622400
            or type(card.get('at')) is not int or not 0<card['at']<=now+86400):
        return False
    base={'kind','symbol','seconds','at'}
    if kind=='review':
        sizes={'side':16,'prices':64,'quantity':24,'pnl':40,'strategy':40}
        return (set(card)<=base|{'start'}|set(sizes) and type(card.get('start')) is int
                and 0<card['start']<=card['at'] and all(social.valid_text(card.get(k,''),v) for k,v in sizes.items()))
    if kind!='chart' or set(card)-base-{'bars','markers','lines','studies'}:
        return False
    bars,markers,lines,studies=[card.get(k,[]) for k in ('bars','markers','lines','studies')]
    return (numbers(bars,320,4) and bool(bars) and numbers(markers,72,3)
            and all(x in (0,1) for x in markers[2::3]) and type(lines) is list and len(lines)<=10
            and all(numbers(line,24,2) for line in lines) and type(studies) is list and len(studies)<=4
            and all(numbers(line,80,minimum=-1) and len(line)*4==len(bars) for line in studies))


def public_quote(db,key,day):
    if not social.owner_of(db,key,day):
        return False
    return key[0]=='s' or key[0]=='n' and bool(db.execute(
        "SELECT 1 FROM social_notes WHERE id=? AND visibility='public'",(int(key[1:]),)).fetchone())


def write_note(db,now,who,data,day,reply):
    body,tags,photos,privacy=[data.get(k,d) for k,d in (('body',''),('topics',[]),('photos',[]),('visibility',''))]
    card=data.get('card',{})
    quote=data.get('quote','')
    key=data.get('item')
    edit=data['op']=='edit'
    if (not valid_card(card,now) or not social.valid_text(body,1000) or not (body.strip() or photos or card.get('kind') in ('review','chart'))
            or privacy not in ('public','followers','self') or type(tags) is not list or len(tags)>5
            or not all(social.valid_text(t,20) and t.strip() and not re.search(r'[,#\s]',t) for t in tags)
            or type(photos) is not list or len(photos)>4 or not all(type(x) is str for x in photos)
            or len(set(photos))!=len(photos) or type(quote) is not str
            or quote and (quote==key or not public_quote(db,quote,day))):
        return reply('FORMAT',400)
    if edit and (social.owner_of(db,key,day)!=who or key[0]!='n'):
        return reply('DENIED',403)
    # Existing images and legacy chart cards remain readable. Edits cannot replace them.
    if edit:
        i=int(key[1:])
        old=[p for p, in db.execute("SELECT id FROM social_media WHERE post=? AND owner=? ORDER BY position",(i,who))]
        previous=db.execute("SELECT card FROM note_details WHERE post=?",(i,)).fetchone()
        prior=json.loads(previous[0]) if previous else {}
        def identity(c):
            defaults={'kind':'note','lines':[],'markers':[],'studies':[],'prices':'','quantity':'','pnl':'','strategy':''}
            return {**defaults,**c}
        if old!=photos or identity(prior)!=identity(card):
            return reply('FORMAT',400)
    elif card.get('kind')=='review':
        if len(photos)!=1:return reply('FORMAT',400)
        row=db.execute("""SELECT t.meta FROM trade_images t JOIN social_media m ON t.id=m.id
            WHERE m.id=? AND m.owner=? AND m.slot='trade' AND m.post IS NULL AND m.created>=?""",
            (photos[0],who,now-3600)).fetchone()
        if not row or {k:v for k,v in card.items() if k!='strategy'}!=json.loads(row[0])['card']:
            return reply('FORMAT',400)
    elif photos or card.get('kind','note')!='note':
        return reply('FORMAT',400)
    fields=(body.strip(),','.join(dict.fromkeys(tags)),privacy)
    if edit:
        db.execute("UPDATE social_notes SET body=?,topics=?,visibility=? WHERE id=?",(*fields,i))
    else:
        if db.execute("SELECT count(*) FROM social_notes WHERE author=? AND created>?",(who,now-86400)).fetchone()[0]>=50:
            return reply('QUOTA',429)
        i=db.execute("INSERT INTO social_notes(author,body,topics,visibility,created) VALUES(?,?,?,?,?)",
                     (who,*fields,now)).lastrowid
    db.executemany("UPDATE social_media SET post=?,position=? WHERE id=?",[(i,n,p) for n,p in enumerate(photos)])
    db.execute("INSERT OR REPLACE INTO note_details VALUES(?,?,?,?,?,?)",
               (i,card.get('kind','note'),card.get('symbol','').lstrip('@').upper(),json.dumps(card),quote,now if edit else 0))
    return reply(json.dumps(dict(ok=True,item='n'+str(i))))


def discussion(db,now,who,data,day,reply):
    key=data.get('item')
    owner=social.owner_of(db,key,day)
    if not owner:
        return reply('UNKNOWN',404)
    op=data['op']
    offset=data.get('offset',0)
    if type(offset) is not int or not 0<=offset<=100000:
        return reply('FORMAT',400)
    def author_of(i):
        if type(i) is int and 0<i<2**63:
            row=db.execute("SELECT who FROM social_comments WHERE id=? AND item=? AND who IN ("+social.ENABLED+")",(i,key)).fetchone()
            return row[0] if row else None
    if op in ('react','pinReply'):
        i,on=data.get('id'),data.get('on')
        target=author_of(i)
        if not target or type(on) is not bool:
            return reply('FORMAT',400)
        if op=='react':
            if on:
                if db.execute("INSERT OR IGNORE INTO reply_likes VALUES(?,?)",(i,who)).rowcount:
                    social.notify(db,target,who,'like',key,now)
            else:
                db.execute("DELETE FROM reply_likes WHERE id=? AND who=?",(i,who))
        else:
            if owner!=who:
                return reply('DENIED',403)
            if on:
                db.execute("UPDATE reply_info SET pinned=0 WHERE id IN (SELECT id FROM social_comments WHERE item=?)",(key,))
            db.execute("""INSERT INTO reply_info VALUES(?,0,'',?) ON CONFLICT(id) DO UPDATE SET pinned=excluded.pinned""",(i,on))
    if op=='comment':
        body,photo,parent=data.get('body',''),data.get('photo',''),data.get('parent',0)
        target=author_of(parent)
        if (not social.valid_text(body,200) or photo!='' or not body.strip()
                or type(parent) is not int or parent and not target):
            return reply('FORMAT',400)
        i=db.execute("INSERT INTO social_comments(item,who,body,created) VALUES(?,?,?,?)",
                     (key,who,body.strip(),now)).lastrowid
        db.execute("INSERT INTO reply_info VALUES(?,?,?,0)",(i,parent,photo))
        recipients={owner}
        if target:recipients.add(target)
        for name in set(re.findall(r'@([A-Za-z0-9_]{1,32})',body)[:5]):
            if db.execute(social.ENABLED+" AND name=?",(name,)).fetchone():
                recipients.add(name)
        # Mentions never disclose a private post to someone without access.
        for name in recipients:
            social.bind(db,name)
            if social.owner_of(db,key,day) and db.execute(social.ENABLED+" AND name=?",(who,)).fetchone():
                social.notify(db,name,who,'comment',key,now)
        social.bind(db,who)
    order="likes DESC," if data.get('hot') is True else ""
    rows=db.execute("""SELECT c.id,c.who,c.body,c.created,coalesce(r.parent,0),coalesce(r.photo,''),
        coalesce(r.pinned,0) AS pin,(SELECT count(*) FROM reply_likes l WHERE l.id=c.id) AS likes,
        EXISTS(SELECT 1 FROM reply_likes l WHERE l.id=c.id AND l.who=viewer())
        FROM social_comments c LEFT JOIN reply_info r ON c.id=r.id
        WHERE c.item=? AND c.who IN ("""+social.ENABLED+") ORDER BY pin DESC,"+order+"c.id DESC LIMIT 21 OFFSET ?",(key,offset)).fetchall()
    comments=[dict(id=i,author=a,body=b,stamp=t,parent=p,target=author_of(p) or '',photo=photo,pinned=bool(pin),
                   likes=n,liked=bool(liked)) for i,a,b,t,p,photo,pin,n,liked in rows[:20]]
    return reply(json.dumps(dict(comments=comments,more=len(rows)>20),ensure_ascii=False))


def indicator_action(db,now,who,data,day,reply):
    key=data.get('item')
    owner=social.owner_of(db,key,day)
    if not owner or key[0]!='s':
        return reply('UNKNOWN',404)
    i=int(key[1:])
    access=db.execute("SELECT access FROM community_pine WHERE id=?",(i,)).fetchone()[0]
    allowed=access!='invite' or owner==who or db.execute(
        "SELECT 1 FROM pine_members WHERE script=? AND username=? AND (expires=0 OR expires>?)",(i,who,now)).fetchone()
    op=data['op']
    if op=='requestAccess':
        if allowed:return reply('DENIED',403)
        if db.execute("INSERT OR IGNORE INTO indicator_requests VALUES(?,?)",(i,who)).rowcount:
            social.notify(db,owner,who,'script',key,now)
    elif op=='decline':
        if owner!=who or not social.valid_text(data.get('author'),32):
            return reply('DENIED',403)
        db.execute("DELETE FROM indicator_requests WHERE script=? AND who=?",(i,data['author']))
    elif op=='rate':
        if not allowed or owner==who:return reply('DENIED',403)
        score=data.get('score')
        if type(score) is not int or not 1<=score<=5:return reply('FORMAT',400)
        db.execute("INSERT OR REPLACE INTO indicator_votes VALUES(?,?,?)",(i,who,score))
    elif op=='used':
        if not allowed:return reply('DENIED',403)
        db.execute("INSERT OR IGNORE INTO indicator_users VALUES(?,?)",(i,who))
    elif op=='scriptInfo':
        if owner!=who:return reply('DENIED',403)
        limits=dict(description=300,manual=600,params=400,symbols=120,frames=80,version=24,changes=400)
        fields={k:data.get(k,'') for k in limits}
        if not all(social.valid_text(v,limits[k]) for k,v in fields.items()):
            return reply('FORMAT',400)
        cover,previous=data.get('cover',''),data.get('previous','')
        if type(cover) is not str or type(previous) is not str:return reply('FORMAT',400)
        if previous:
            if (not re.fullmatch(r's[1-9][0-9]{0,17}',previous) or not db.execute(
                    "SELECT 1 FROM community_pine WHERE id=? AND owner=? AND access=? AND id<?",
                    (int(previous[1:]),who,access,i)).fetchone() or db.execute(
                    "SELECT 1 FROM indicator_info WHERE previous=? AND script<>?",(previous,i)).fetchone()):
                return reply('FORMAT',400)
        old=db.execute("SELECT cover FROM indicator_info WHERE script=?",(i,)).fetchone()
        if not old or cover!=old[0]:
            if cover and not social.media_ready(db,who,[cover]):return reply('FORMAT',400)
            if old:db.execute("UPDATE social_media SET slot='discard' WHERE id=?",(old[0],))
            if cover:db.execute("UPDATE social_media SET slot='indicator' WHERE id=?",(cover,))
        symbols=','.join(x.lstrip('@').upper() for x in re.split(r'[，,、\s]+',fields['symbols']) if x)
        db.execute("INSERT OR REPLACE INTO indicator_info VALUES(?,?,?,?,?)",
                   (i,json.dumps(fields,ensure_ascii=False),cover,previous,symbols))
    return reply('{"ok":true}')


def interval(day,period,ago):
    today=date.fromisoformat(day)
    if period=='week':
        start=today-timedelta(days=today.weekday()+ago*7)
        end=start+timedelta(days=7)
    else:
        y,m=divmod(today.year*12+today.month-1-ago,12)
        start=date(y,m+1,1)
        end=(start+timedelta(days=32)).replace(day=1)
    return start.isoformat(),end.isoformat()


def history_rows(db,board,start,end,author=None):
    groups=defaultdict(list)
    sql="""SELECT author,account_key,day,amount FROM community_history
        WHERE board=? AND day>=? AND day<? AND author IN ("""+social.ENABLED+")"
    args=[board,start,end]
    if author:
        sql+=" AND author=?"
        args.append(author)
    for name,key,d,n in db.execute(sql+" ORDER BY day",args):
        groups[name,key].append((d,n))
    rows=[]
    for (name,_),records in groups.items():
        amount=peak=drawdown=streak=best=wins=0
        dates=[]
        curve=[]
        prev=None
        for d,n in records:
            current=date.fromisoformat(d)
            if prev:
                expected=prev+timedelta(days=1)
                while expected.weekday()>=5:
                    expected+=timedelta(days=1)
                if current>expected:streak=0
            prev=current
            amount+=n
            peak=max(peak,amount)
            drawdown=max(drawdown,peak-amount)
            if n>0:wins+=1
            streak=streak+1 if n>0 else 0
            best=max(best,streak)
            dates.append(d)
            curve.append(amount)
        rows.append(dict(author=name,days=len(records),wins=wins,streak=best,drawdown=drawdown,
                         amount=amount,curve=curve,dates=dates))
    return rows


def standings(db,who,board,start,end,period,only,offset,limit):
    rows=history_rows(db,board,start,end)
    if period=='stable':
        rows=[r for r in rows if r['days']>=5]
    if period=='streak':
        rows=[r for r in rows if r['streak']>0]
    def order(r):
        sort=()
        if period=='stable':sort=(-r['wins']/r['days'],r['drawdown'])
        if period=='streak':sort=(-r['streak'],)
        return sort+(-r['amount'],r['author'],r['dates'][0])
    rows.sort(key=order)
    for n,r in enumerate(rows,1):r['place']=n
    if only:
        followed={a for a, in db.execute("SELECT author FROM follows WHERE who=?",(who,))}
        rows=[r for r in rows if r['author'] in followed]
    return rows[offset:offset+limit],len(rows)>offset+limit


def decorate(db,who,day,board,page,user,mode,period,ago,result):
    stats={}
    result.update(studio=True,tradeImages=1,stats=stats)
    if page=='home':
        topics=Counter()
        for tags, in db.execute("""SELECT topics FROM social_notes WHERE removed=0 AND visibility='public'
                AND author IN ("""+social.ENABLED+""") AND 'n'||id NOT IN (SELECT item FROM social_hidden WHERE who=viewer())
                ORDER BY created DESC LIMIT 300"""):
            topics.update(t for t in tags.split(',') if t)
        result['hot']=[t for t,_ in topics.most_common(6)]
    if page=='profile':
        stats['personal']=history_rows(db,board,*interval(day,'month',0),author=user)
    if page=='rank' and period:
        start,end=interval(day,period,ago)
        stats['period']=start+' – '+(date.fromisoformat(end)-timedelta(days=1)).isoformat()
    if page=='scripts' and mode=='creator':
        stats['scripts'],stats['uses'],stats['saves'],stats['requests']=db.execute("""
            SELECT count(*),coalesce(sum((SELECT count(*) FROM indicator_users WHERE script=p.id)),0),
                coalesce(sum((SELECT count(*) FROM social_marks WHERE item='s'||p.id AND kind='save')),0),
                coalesce(sum((SELECT count(*) FROM indicator_requests WHERE script=p.id)),0)
            FROM community_pine p WHERE owner=?""",(who,)).fetchone()
    # Bound the number of SQL calls by content types, not by cards on screen.
    notes={int(p['item'][1:]):p for p in result['posts'] if p['item'][0]=='n'}
    if notes:
        marks=','.join('?' for _ in notes)
        sql="""SELECT post,card,edited,CASE WHEN quote!='' AND (
            EXISTS(SELECT 1 FROM social_notes n WHERE n.id=CAST(substr(quote,2) AS INTEGER)
                AND quote='n'||n.id AND n.removed=0 AND n.visibility='public' AND n.author IN ("""+social.ENABLED+"""))
            OR EXISTS(SELECT 1 FROM community_pine p WHERE p.id=CAST(substr(quote,2) AS INTEGER)
                AND quote='s'||p.id AND p.owner IN ("""+social.ENABLED+""")))
            THEN quote ELSE '' END FROM note_details WHERE post IN ("""+marks+")"
        for i,card,edited,quote in db.execute(sql,list(notes)):
            notes[i].update(card=json.loads(card),edited=edited,quote=quote)
    scripts={int(p['item'][1:]):p for p in result['posts'] if p['item'][0]=='s'}
    if not scripts:
        return
    marks=','.join('?' for _ in scripts)
    sql="""SELECT p.id,m.details,m.cover,m.previous,n.script,
           (SELECT count(*) FROM indicator_users u WHERE u.script=p.id),
           (SELECT count(*) FROM social_marks s WHERE s.item='s'||p.id AND s.kind='save'),
           EXISTS(SELECT 1 FROM indicator_requests r WHERE r.script=p.id AND r.who=viewer()),
           coalesce(round(avg(v.score),1),0),count(v.score),
           coalesce(max(CASE WHEN v.who=viewer() THEN score END),0)
           FROM community_pine p LEFT JOIN indicator_info m ON m.script=p.id
           LEFT JOIN indicator_info n ON n.previous='s'||p.id
           LEFT JOIN indicator_votes v ON v.script=p.id
           WHERE p.id IN ("""+marks+") GROUP BY p.id"
    for i,details,cover,previous,newer,users,saves,requested,rating,votes,mine in db.execute(sql,list(scripts)):
        info=json.loads(details) if details else {}
        info.update(cover=cover or '',previous=previous or '',next='s'+str(newer) if newer else '',
                    users=users,saves=saves,requested=bool(requested),rating=rating,votes=votes,mine=mine)
        scripts[i]['indicator']=info
    owned=[i for i,p in scripts.items() if p['author']==who and p['access']=='invite']
    if owned:
        marks=','.join('?' for _ in owned)
        sql="""SELECT script,who FROM (SELECT script,who,
            row_number() OVER (PARTITION BY script ORDER BY rowid) AS position
            FROM indicator_requests WHERE script IN ("""+marks+") AND who IN ("+social.ENABLED+")) WHERE position<=30"
        for i,name in db.execute(sql,owned):
            scripts[i]['indicator'].setdefault('applicants',[]).append(name)
        for i in owned:
            scripts[i]['indicator'].setdefault('applicants',[])
