"""Private CME analytics on the authenticated pine-social route.

V1 accepts only paired closes. An account key distinguishes two subaccounts of
the same user, never authorizes access. The caller owns the SQLite transaction.
There is deliberately no publication, ranking, follower or broker integration.
"""
from datetime import date, datetime, timedelta
from zoneinfo import ZoneInfo
import json
import re
import sqlite3

_CHICAGO = ZoneInfo('America/Chicago')
_SOURCES = ('STATEMENT', 'TDV_PAIR', 'RITHMIC_FIFO', 'RITHMIC_BRACKET')
_PAGE = 128
_BATCH = 48
_MAX_SQL = (1 << 63) - 1
_KEY = re.compile('[a-f0-9]{64}')
_CONTROL = re.compile(r'[\x00-\x1f\x7f-\x9f\u202a-\u202e\u2066-\u2069]')


def schema(db):
    # Keep initialization atomic with the existing service migration.
    for sql in (
        """CREATE TABLE IF NOT EXISTS pc_account(
            id INTEGER PRIMARY KEY, owner TEXT NOT NULL, scope BLOB NOT NULL,
            broker INTEGER NOT NULL, ccy TEXT NOT NULL,
            generation INTEGER NOT NULL DEFAULT 0, blocked INTEGER NOT NULL DEFAULT 0,
            rev INTEGER NOT NULL DEFAULT 0, UNIQUE(owner,scope))""",
        """CREATE TABLE IF NOT EXISTS pc_symbol(
            id INTEGER PRIMARY KEY, account INTEGER NOT NULL,
            symbol TEXT NOT NULL, UNIQUE(account,symbol))""",
        """CREATE TABLE IF NOT EXISTS pc_close(
            account INTEGER NOT NULL, instrument INTEGER NOT NULL,
            day INTEGER NOT NULL, rev INTEGER NOT NULL,
            trade_id TEXT NOT NULL, position TEXT NOT NULL, side INTEGER NOT NULL,
            qty INTEGER NOT NULL, opened_price INTEGER NOT NULL, closed_price INTEGER NOT NULL,
            opened INTEGER NOT NULL, closed INTEGER NOT NULL, gross INTEGER, fees INTEGER, net INTEGER,
            known INTEGER NOT NULL, source INTEGER NOT NULL,
            entry TEXT NOT NULL, entry_order TEXT NOT NULL, entry_size INTEGER NOT NULL, entry_day INTEGER,
            exit TEXT NOT NULL, exit_order TEXT NOT NULL, exit_size INTEGER NOT NULL, exit_day INTEGER,
            UNIQUE(account,trade_id), UNIQUE(instrument,entry,exit), UNIQUE(account,rev))""",
        "CREATE INDEX IF NOT EXISTS pc_other_leg ON pc_close(instrument,exit)",
        "CREATE INDEX IF NOT EXISTS pc_by_day ON pc_close(account,day)",
        "CREATE INDEX IF NOT EXISTS pc_expiry ON pc_close(day)",
        """CREATE TABLE IF NOT EXISTS pc_day(
            account INTEGER NOT NULL, day INTEGER NOT NULL,
            closes INTEGER NOT NULL, net INTEGER, pending INTEGER NOT NULL,
            gross INTEGER, fees INTEGER, qty INTEGER NOT NULL, wins INTEGER NOT NULL, losses INTEGER NOT NULL,
            PRIMARY KEY(account,day)) WITHOUT ROWID""",
        "CREATE INDEX IF NOT EXISTS pc_day_expiry ON pc_day(day)",
        """CREATE TRIGGER IF NOT EXISTS pc_remove_member AFTER DELETE ON users BEGIN
            DELETE FROM pc_account WHERE owner=OLD.name; END""",
        """CREATE TRIGGER IF NOT EXISTS pc_remove_account AFTER DELETE ON pc_account BEGIN
            DELETE FROM pc_close WHERE account=OLD.id;
            DELETE FROM pc_day WHERE account=OLD.id;
            DELETE FROM pc_symbol WHERE account=OLD.id; END""",
    ):
        db.execute(sql)


def window(now):
    """Two calendar months, not 60 days. A Nov 30 evening Dec 1 close belongs to Dec."""
    month = datetime.fromtimestamp(now, _CHICAGO).date().replace(day=1)
    first = (month - timedelta(days=1)).replace(day=1)
    last = (month + timedelta(days=32)).replace(day=1) - timedelta(days=1)
    return first, last


def prune(db, now, limit=2048):
    """One indexed sweep. Caller commits and repeats while the batch is full.

    The API filters by the same boundary even if the timer was offline. Do
    not reset account revisions or deletion barriers at a month boundary.
    """
    cutoff = window(now)[0].toordinal()
    n = -1 if limit is None else limit
    doomed = db.execute("SELECT rowid,instrument FROM pc_close WHERE day<? LIMIT ?", (cutoff, n)).fetchall()
    db.executemany("DELETE FROM pc_close WHERE rowid=?", ((rowid,) for rowid, _ in doomed))
    db.execute("DELETE FROM pc_day WHERE day<?", (cutoff,))
    db.executemany("""DELETE FROM pc_symbol WHERE id=? AND
        NOT EXISTS(SELECT 1 FROM pc_close WHERE instrument=?)""", ((s,s) for s in {r[1] for r in doomed}))
    return len(doomed)


def _int(x, minimum=0, maximum=_MAX_SQL):
    return type(x) is int and minimum <= x <= maximum


def _text(x, empty=False):
    return (type(x) is str and (x or empty) and x.strip() == x
            and len(x.encode()) <= 160 and not _CONTROL.search(x))


def _day(x, ms):
    if type(x) is not str or len(x) != 10:
        raise ValueError
    d = date.fromisoformat(x)
    if d.isoformat() != x:
        raise ValueError
    # The client has the product-specific CME schedule and broker trade
    # dates. Bound these against the fill as in CmeTradingCalendars.parse,
    # including extended holiday sessions. Never substitute a UTC date.
    local = datetime.fromtimestamp(ms // 1000, _CHICAGO).date()
    if not 0 <= (d - local).days <= 6:
        raise ValueError
    return d.toordinal()


def _validate(row, broker, now):
    if (type(row) is not list or len(row) != 25 or
            not all(_text(row[i], i == 2) for i in (1,2,3,15,16,19,20)) or
            not all(_int(row[i], -1, 1) and row[i] != 0 for i in (4,23,24)) or
            not row[4] == row[23] == -row[24] or row[15] == row[19] or
            not _int(row[5], 1, 10**9) or not all(_int(row[i], row[5], 10**9) for i in (17,21)) or
            not all(_int(row[i], -10**16, 10**16) for i in (6,7)) or
            not all(_int(row[i], 1, now*1000 + 180000) for i in (8,9)) or row[8] > row[9] or
            not all(x is None or _int(x, -10**14, 10**14) for x in row[10:13]) or
            (row[11] is not None and row[11] < 0 and None in row[10:13]) or
            (None not in row[10:13] and row[10] - row[11] != row[12]) or
            type(row[13]) is not bool or (not row[13] and row[8] != row[9]) or
            row[14] not in _SOURCES or
            (row[14] != 'STATEMENT' and (row[14] == 'TDV_PAIR') != (broker == 1))):
        raise ValueError
    day = _day(row[0], row[9])
    if row[18] is not None:
        _day(row[18], row[8])
    if row[22] is not None:
        _day(row[22], row[9])
    # A simultaneous pair can lack an entry/exit direction. Only an
    # unambiguous broker trade date takes priority over the session template.
    broker_days = {x for x in row[18:23:4] if x is not None}
    broker_day = row[22] if row[13] else next(iter(broker_days)) if len(broker_days) == 1 else None
    if broker_day is not None and broker_day != row[0]:
        raise ValueError
    return day


# The 25-element network row carries explicit sides for both executions.
# The table stores the side once and reconstructs its opposite on read.
_SELECT = """SELECT c.day,c.trade_id,c.position,s.symbol,c.side,c.qty,
    c.opened_price,c.closed_price,c.opened,c.closed,c.gross,c.fees,c.net,c.known,c.source,
    c.entry,c.entry_order,c.entry_size,c.entry_day,c.exit,c.exit_order,c.exit_size,c.exit_day,
    c.rev,c.rowid FROM pc_close c JOIN pc_symbol s ON s.id=c.instrument """


def _iso(ordinal):
    return date.fromordinal(ordinal).isoformat() if ordinal is not None else None


def _row(result):
    row = list(result[:23])
    for index in (0,18,22):
        row[index] = _iso(row[index])
    row[13] = bool(row[13])
    row[14] = _SOURCES[row[14]]
    return row + [row[4], -row[4]]


def _merge(old, new):
    # Aliases (particularly statement vs broker close ids) may differ.
    # The two actual executions, quantities and prices must agree exactly.
    if any(old[i] != new[i] for i in (0,3,4,5,6,7,8,9,15,16,17,19,20,21)):
        return None
    if any(old[i] is not None and new[i] is not None and old[i] != new[i] for i in (18,22)):
        return None
    prefer = old[14] == 'STATEMENT' and new[14] != 'STATEMENT'
    merged = list(new if prefer else old)
    merged[13] = old[13] or new[13]
    for i in (10,11,12,18,22):
        if old[i] is not None and new[i] is not None and old[i] != new[i]:
            if not prefer or i == 10:
                return None
        merged[i] = new[i] if new[i] is not None else old[i]
    if None not in merged[10:13] and merged[10] - merged[11] != merged[12]:
        return None
    return merged


def _fits(db, instrument, row, skip):
    # One leg may be shared by many partial closes, or by a reversal.
    # A fill ID cannot change identity, direction or total allocation.
    for i, side, price, stamp in ((15,row[23],row[6],row[8]), (19,row[24],row[7],row[9])):
        args = instrument, row[i]
        matches = db.execute("""SELECT rowid,entry_order,entry_size,side,opened_price,opened,entry_day,qty
            FROM pc_close WHERE instrument=? AND entry=? UNION ALL
            SELECT rowid,exit_order,exit_size,-side,closed_price,closed,exit_day,qty
            FROM pc_close WHERE instrument=? AND exit=?""", args + args)
        used = row[5]
        for rid, order, size, sign, value, ms, day, qty in matches:
            if rid == skip:
                continue
            if ((order,size,sign,value,ms) != (row[i+1],row[i+2],side,price,stamp) or
                    day is not None and row[i+3] is not None and _iso(day) != row[i+3]):
                return False
            used += qty
            if used > row[i+2]:
                return False
    return True


def _write(db, aid, rev, day, row):
    symbol = db.execute("SELECT id FROM pc_symbol WHERE account=? AND symbol=?", (aid,row[3])).fetchone()
    instrument = symbol[0] if symbol else None
    existing = db.execute(_SELECT + "WHERE c.account=? AND c.trade_id=?", (aid,row[1])).fetchone()
    if existing is None and instrument is not None:
        existing = db.execute(_SELECT + """WHERE (c.instrument=? AND c.entry=? AND c.exit=?)
            OR (c.instrument=? AND c.entry=? AND c.exit=?)""",
            (instrument,row[15],row[19],instrument,row[19],row[15])).fetchone()
    if existing is not None:
        old = _row(existing)
        row = _merge(old, row)
        if row is None:
            return -1
        if row == old:
            return 0
    if instrument is None:
        instrument = db.execute("INSERT INTO pc_symbol(account,symbol) VALUES(?,?)", (aid,row[3])).lastrowid
    rid = existing[-1] if existing else None
    if not _fits(db, instrument, row, rid):
        return -1
    if rid is not None:
        db.execute("DELETE FROM pc_close WHERE rowid=?", (rid,))
    values = [aid,instrument,day,rev,row[1],row[2],*row[4:14],_SOURCES.index(row[14]),*row[15:23]]
    for i in (20,24):
        if values[i] is not None:
            values[i] = date.fromisoformat(values[i]).toordinal()
    db.execute("""INSERT INTO pc_close VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""", values)
    return 1


def _summarize(db, aid, day):
    # Recompute from canonical pairs, never add two devices' day totals.
    db.execute("""INSERT OR REPLACE INTO pc_day
           SELECT account,day,count(*),sum(net),count(*)-count(net),sum(gross),sum(fees),
                  sum(qty),sum(CASE WHEN net>0 THEN 1 ELSE 0 END),sum(CASE WHEN net<0 THEN 1 ELSE 0 END)
           FROM pc_close WHERE account=? AND day=? GROUP BY account,day""", (aid,day))


def handle(db, now, owner, data, reply):
    """Only called from the authenticated community dispatcher, never publicly."""
    def ok(**body):
        return reply(json.dumps(dict(ok=True, **body), ensure_ascii=False, separators=(',',':')))

    try:
        action = data.get('action')
        fields = {'op','v','action','key','channel','ccy'}
        if action == 'pull':
            fields.add('after')
            if 'generation' in data:
                fields.add('generation')
        elif action in ('push','erase'):
            fields.add('generation')
            if action == 'push':
                fields.add('rows')
        else:
            raise ValueError
        if (set(data) != fields or data['op'] != 'privateCalendar' or not _int(data['v'],1,1)
                or not _KEY.fullmatch(data['key']) or data['channel'] not in ('TDV','RITHMIC')
                or not re.fullmatch('[A-Z]{3}',data['ccy']) or not _int(data.get('after',0))
                or not _int(data.get('generation',0))):
            raise ValueError
        broker = 1 if data['channel'] == 'TDV' else 2
        scope = bytes.fromhex(data['key'])
        if action == 'push':
            if type(data['rows']) is not list or not 1 <= len(data['rows']) <= _BATCH:
                raise ValueError
            batch = [(_validate(row,broker,now),row) for row in data['rows']]
    except (TypeError, ValueError, OverflowError):
        return reply('FORMAT',400)

    first, last = window(now)
    lo, hi = first.toordinal(), last.toordinal()
    acc = db.execute("""SELECT id,broker,ccy,generation,blocked,rev
        FROM pc_account WHERE owner=? AND scope=?""", (owner,scope)).fetchone()
    if acc is not None and (broker,data['ccy']) != acc[1:3]:
        return reply('SCOPE',409)
    aid, _, _, generation, blocked, rev = acc or (None,broker,data['ccy'],0,0,0)
    stale = data.get('generation',generation) != generation

    if action == 'pull':
        after = 0 if stale or data['after'] > rev else data['after']
        results = db.execute(_SELECT + """WHERE c.account=? AND c.rev>? AND c.day BETWEEN ? AND ?
            ORDER BY c.rev LIMIT ?""", (aid, after, lo, hi, _PAGE+1)).fetchall()
        page = results[:_PAGE]
        more = len(results) > _PAGE
        response = dict(generation=generation,blockedMs=blocked,first=first.isoformat(),last=last.isoformat(),
                        rows=[_row(r) for r in page],after=page[-1][-2] if more else rev,more=more)
        if not more:
            response['days'] = [[_iso(day),count,net,pending] for day,count,net,pending in db.execute(
                """SELECT day,closes,net,pending FROM pc_day
                   WHERE account=? AND day BETWEEN ? AND ? ORDER BY day""", (aid,lo,hi))]
        return ok(**response)

    if stale:
        return reply('STALE',409)
    if action == 'push':
        eligible = [(d,r) for d,r in batch if lo <= d <= hi and r[9] > blocked]
        expired = len(batch) - len(eligible)
        if not eligible:
            return ok(generation=generation,conflicts=0,expired=expired,changed=0)
    if aid is None:
        aid = db.execute("""INSERT INTO pc_account(owner,scope,broker,ccy)
                            VALUES(?,?,?,?)""", (owner,scope,broker,data['ccy'])).lastrowid
    if action == 'erase':
        # Include an already accepted close if a client clock ran ahead.
        latest = db.execute('SELECT max(closed) FROM pc_close WHERE account=?', (aid,)).fetchone()[0]
        for table in ('pc_close','pc_symbol','pc_day'):
            db.execute(f"DELETE FROM {table} WHERE account=?", (aid,))
        # In-flight pushes fail by generation. Later logins must not restore an
        # erased account from an old laptop even after learning the new token.
        db.execute("""UPDATE pc_account SET generation=generation+1,rev=0,blocked=max(blocked,?)
            WHERE id=?""", (max(now*1000 + 999, latest or 0), aid))
        return ok(generation=generation+1)

    conflicts = changed = 0
    touched = set()
    db.execute('SAVEPOINT calendar_push')
    try:
        for d,r in eligible:
            state = _write(db, aid, rev+1, d, r)
            if state < 0:
                conflicts += 1
            elif state > 0:
                changed += 1
                rev += 1
                touched.add(d)
        if changed:
            for d in touched:
                _summarize(db, aid, d)
            db.execute("UPDATE pc_account SET rev=? WHERE id=?", (rev,aid))
    except sqlite3.OperationalError as exc:
        db.execute('ROLLBACK TO calendar_push')
        if 'integer overflow' in str(exc):
            return reply('OVERFLOW',422)
        raise
    finally:
        db.execute('RELEASE calendar_push')
    return ok(generation=generation,conflicts=conflicts,expired=expired,changed=changed)
