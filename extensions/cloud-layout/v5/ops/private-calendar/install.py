"""UniTrading private calendar, Ubuntu. Run the intact ZIP using /usr/bin/python3 -I -B."""
import argparse
import ast
from contextlib import closing, contextmanager
import fcntl
import hashlib
import json
import os
from pathlib import Path
import shutil
import sqlite3
import stat
import subprocess
import sys
import tempfile
import time
import types
import zipfile
from zoneinfo import ZoneInfo

HOST = 'unitrading.online'
APP = Path('/opt/utauth')
DB = Path('/var/lib/utauth/accounts.db')
ROOT = Path('/root')
PREFIX = 'ut-keepdb-private-calendar-'
SERVICE = 'utauth.service'
JOB = 'utauth-private-calendar.service'
TIMER = 'utauth-private-calendar.timer'
SYSTEMD = Path('/etc/systemd/system')
LOCK = Path('/run/utauth-private-calendar.lock')
SAFE = dict(PATH='/usr/sbin:/usr/bin:/sbin:/bin', LANG='C.UTF-8', HOME='/root')
MODULE = 'private_calendar.py'
CLEANER = 'private_calendar_prune.py'
ENTRY = 'service.py'
PROGRAM = (MODULE, CLEANER, JOB, TIMER, ENTRY)
DEPENDENCIES = ('community_extra.py', 'community_studio.py', 'community_media.py', 'community_hub.py')
SCHEMA = '    import private_calendar\n    private_calendar.schema(db)\n'
ROUTE = ("    if op == 'privateCalendar':\n"
         "        import private_calendar\n"
         "        return private_calendar.handle(db, now, who, data, reply)\n")
MUTED = """    if db.execute("SELECT 1 FROM social_muted WHERE name=?",(who,)).fetchone():
        return reply('DENIED',403)
"""
STUDIO = '    community_studio.schema(db)\n'


def require(value, message):
    if not value:
        raise RuntimeError(message)


def sha(data):
    return hashlib.sha256(data).hexdigest()


def payload():
    with zipfile.ZipFile(sys.argv[0]) as z:
        names = {'__main__.py', 'README.md', MODULE, CLEANER, JOB, TIMER}
        require(set(z.namelist()) == names | {'manifest.json'} and len(z.namelist()) == len(names) + 1,
                '包内文件不完整')
        files = {key: z.read(key) for key in names}
        require(json.loads(z.read('manifest.json')) == {name:sha(raw) for name, raw in files.items()},
                '升级包校验失败')
    compile(files[CLEANER], CLEANER, 'exec')
    module = types.ModuleType('private_calendar')
    sys.modules[module.__name__] = module
    exec(compile(files[MODULE], MODULE, 'exec'), module.__dict__)
    return files, module


def hook(raw):
    """Keep installed Hub, permissions and CME routes verbatim, adding two small hooks."""
    text = raw.decode('utf-8')
    if 'private_calendar' in text or 'privateCalendar' in text:
        require(text.count(SCHEMA) == text.count(ROUTE) == 1, '发现其他版本的私人日历，请先核对')
        clean = text.replace(SCHEMA, '').replace(ROUTE, '')
        require('private_calendar' not in clean and 'privateCalendar' not in clean and
                hook(clean.encode()) == raw, '私人日历挂接点与本版不同')
        return raw
    tree = ast.parse(text)
    lines = text.splitlines(keepends=True)
    for name, anchor in [('social_schema', STUDIO), ('community_social', MUTED),
                         ('handle', '            return community_social(db,now,owner,social_data)')]:
        matches = [f for f in tree.body if isinstance(f, ast.FunctionDef) and f.name == name]
        require(len(matches) == 1 and text.count(anchor) == 1 and
                anchor in ''.join(lines[matches[0].lineno-1:matches[0].end_lineno]), '无法识别已安装的服务入口 ' + name)
    require("prefix = '/ut/v1/'" in text and "op=data.get('op')" in text and
            "if not row: return reply('INVALID',401)" in text and "owner,end=row" in text,
            '鉴权代码有差异，未修改本机服务')
    patched = text.replace(STUDIO, STUDIO + SCHEMA).replace(MUTED, MUTED + ROUTE)
    compile(patched, ENTRY, 'exec')
    return patched.encode()


def check_path(path):
    require(path.resolve() == path and not path.is_symlink(), '拒绝软链接 ' + str(path))
    if path.exists():
        require(path.is_file() and path.stat().st_nlink == 1, '拒绝特殊文件 ' + str(path))


def dest(name):
    return (SYSTEMD if name in (JOB, TIMER) else APP) / name


def read(path):
    check_path(path)
    return path.read_bytes() if path.exists() else None


def digest(data):
    return None if data is None else sha(data)


def inventory():
    state = {n: read(dest(n)) for n in (*PROGRAM, *DEPENDENCIES)}
    require(state[ENTRY] and all(state[n] for n in DEPENDENCIES[:3]),
            '需要已部署的 v5 社区和交易复盘模块')
    require((b'import community_hub' in state[ENTRY]) == bool(state['community_hub.py']),
            '现有 Hub 文件和入口不匹配，保留原部署')
    for name, data in state.items():
        if name.endswith('.py') and data is not None:
            compile(data, name, 'exec')
    return state


def target(files, state):
    check_path(DB)
    require(DB.exists() and DB.stat().st_size > 0, '未找到原有账户库，禁止建立新库')
    for suffix in ('-wal', '-shm', '-journal'):
        check_path(Path(str(DB) + suffix))
    # Keep SQLite sidecars under the account that owns the deployed DB.
    st = DB.stat()
    unit = files[JOB].replace(b'@UID@', str(st.st_uid).encode()).replace(b'@GID@', str(st.st_gid).encode())
    out = {ENTRY:hook(state[ENTRY]), MODULE:files[MODULE], CLEANER:files[CLEANER], JOB:unit, TIMER:files[TIMER]}
    for name in (MODULE, CLEANER, JOB, TIMER):
        require(state[name] in (None, out[name]), '同名文件已有不同内容，未覆盖 ' + name)
    return out


def open_db(path, mode='ro'):
    return sqlite3.connect(path.as_uri() + '?mode=' + mode, timeout=30, uri=True)


@contextmanager
def db_identity():
    # Avoid creating WAL/SHM files owned by root in an unprivileged service directory.
    uid, gid = os.geteuid(), os.getegid()
    st = DB.stat()
    if st.st_uid == uid:
        yield
        return
    try:
        os.setegid(st.st_gid)
        os.seteuid(st.st_uid)
        yield
    finally:
        os.seteuid(uid)
        os.setegid(gid)


def tables(db):
    return {r[0] for r in db.execute("SELECT name FROM sqlite_master WHERE type='table'")}


def counts(db):
    names = tables(db)
    required = {'users','sessions','layouts','social_notes','social_media','community_pine','social_day',
                'community_history','social_muted','access_state'}
    require(required <= names, '原账户库缺少表 ' + ', '.join(sorted(required - names)))
    return {n:db.execute('SELECT count(*) FROM "' + n.replace('"','""') + '"').fetchone()[0]
            for n in sorted(names)}


def check_schema(db, module):
    query = 'SELECT type,name,tbl_name,sql FROM sqlite_master WHERE sql IS NOT NULL'
    with closing(sqlite3.connect(':memory:')) as ref:
        ref.execute('CREATE TABLE users(name TEXT PRIMARY KEY)')
        initial = set(ref.execute(query))
        module.schema(ref)
        expected = set(ref.execute(query)) - initial
        missing = expected - set(db.execute(query))
        require(expected and not missing, '同名表、触发器或索引结构不兼容 ' +
                ', '.join(sorted(obj[1] for obj in missing)))


def snapshot(path):
    require(not path.exists(), '目标备份已存在')
    with closing(sqlite3.connect(path)) as out:
        # No journal file is needed while creating an isolated, unpublished backup.
        out.execute('PRAGMA journal_mode=MEMORY')
        # Acquire the WAL reader under the service identity, then use the installer
        # identity for the target. The target lives in the private root backup area.
        with db_identity():
            source = open_db(DB)
            try:
                source.execute('BEGIN')
                source.execute('SELECT 1 FROM users LIMIT 1').fetchone()
            except BaseException:
                source.close()
                raise
        try:
            source.backup(out, pages=1024)
        finally:
            with db_identity():
                source.close()
        require(out.execute('PRAGMA quick_check').fetchall() == [('ok',)], '账户库备份校验失败')
        return counts(out)


def migrate(path, module):
    # Intentionally never call the general auth init(), which also changes sessions and access state.
    with closing(open_db(path, 'rw')) as db, db:
        db.execute('BEGIN IMMEDIATE')
        before = counts(db)
        writes = db.total_changes
        module.schema(db)
        require(db.in_transaction and db.total_changes == writes, '升级应只增设私有表、索引及触发器')
        check_schema(db, module)
        after = counts(db)
        require(all(after.get(n) == count for n, count in before.items()), '原表记录数发生变化')
        return after


def summary(data):
    print('已核对原有数据', ' '.join('%s=%s' % (key, data[key]) for key in
        ('users','layouts','community_pine','social_notes','social_media','hub_requests') if key in data))


def probe(path, module):
    # Proof of read/write dispatch only on a scratch snapshot. Never sign in to the live service.
    data = dict(op='privateCalendar', v=1, action='pull', key='a'*64,
                channel='TDV', ccy='USD', after=0)
    with closing(open_db(path,'rw')) as db:
        db.execute('BEGIN IMMEDIATE')
        who = 'probe_' + os.urandom(10).hex()
        db.execute('INSERT INTO users(name,pw,until) VALUES(?,?,?)', (who, '', int(time.time()) + 3600))
        body, code = module.handle(db, int(time.time()), who, data, lambda b, status=200:(b,status))
        require(code == 200 and json.loads(body)['rows'] == [], '私有端口副本检查失败')
        db.rollback()


def run(*args, check=True, timeout=120):
    return subprocess.run(args, check=check, stdout=subprocess.PIPE, text=True,
                          stderr=None if check else subprocess.DEVNULL,
                          env=SAFE, timeout=timeout).stdout.strip()


def ctl(*args, check=True):
    return run('systemctl', *args, check=check)


def active(name):
    return ctl('is-active', name, check=False) == 'active'


def enabled(name):
    return ctl('is-enabled', name, check=False) == 'enabled'


def live_check():
    require(active(SERVICE), 'utauth 未运行')
    pid = int(ctl('show', '-p', 'MainPID', '--value', SERVICE))
    proc = Path('/proc') / str(pid)
    require(pid > 1 and (proc/'cwd').samefile(APP) and (proc/'root').samefile('/'),
            '运行目录或根文件系统与标准部署不同')
    env = (proc/'environ').read_bytes().split(b'\0')
    require(all(v == b'UT_DB=' + os.fsencode(DB) for v in env if v.startswith(b'UT_DB=')),
            '服务使用自定义数据库，本包未操作默认库')
    require(shutil.which('curl', path=SAFE['PATH']), '缺少 curl')
    require(sys.executable.startswith('/usr/bin/python3'), '请使用系统 /usr/bin/python3 执行')
    require(APP.resolve() == APP and ROOT.resolve() == ROOT, '安装路径不支持软链接')
    run('systemd-analyze', 'calendar', '*-*-* 00:00:00 America/Chicago')
    ZoneInfo('America/Chicago')


def health(retries):
    # No authenticated credentials. Probe only the existing local reverse proxy.
    for attempt in range(retries):
        try:
            code = run('curl','-q','--noproxy','*','--resolve', HOST+':443:127.0.0.1',
                       '-sS','--max-time','4','-o','/dev/null','-w','%{http_code}',
                       '-H','Content-Type: application/json','-d','{"op":"privateCalendar"}',
                       'https://' + HOST + '/ut/v1/pine-social',timeout=6)
            if code == '401':
                return
            if code not in ('502','503','504'):
                raise RuntimeError('匿名请求期望 401，收到 ' + code)
        except (subprocess.TimeoutExpired, subprocess.CalledProcessError):
            if attempt == retries - 1:
                raise
        time.sleep(1)
    raise RuntimeError('本机 HTTPS 检查失败')


def check(files, module):
    live_check()
    state = inventory()
    updated = target(files, state)
    for key in (JOB, TIMER):
        if state[key] is None:
            require(not ctl('show','-p','FragmentPath','--value',key,check=False),
                    '存在其他来源的同名系统任务 ' + key)
    size = DB.stat().st_size
    wal = Path(str(DB) + '-wal')
    if wal.exists():
        size += wal.stat().st_size
    require(shutil.disk_usage(ROOT).free > size + 64*1024**2 and
            shutil.disk_usage(DB.parent).free > 16*1024**2, '磁盘剩余空间不足')
    with tempfile.TemporaryDirectory(dir=ROOT, prefix='check-calendar-') as tmp:
        test = Path(tmp) / 'accounts.db'
        summary(snapshot(test))
        require(migrate(test, module) == migrate(test, module), '副本重复建表不一致')
        probe(test, module)
    health(1)
    print('CHECK OK', 'Hub4' if state['community_hub.py'] else 'v5', '双次迁移及私有查询演练通过')
    return state, updated


def verify(files, module):
    health(15)
    live_check()
    state = inventory()
    require(all(state[k] == v for k,v in target(files, state).items()), '安装内容不匹配')
    require(active(TIMER) and enabled(TIMER), '清理定时器未启用')
    with db_identity(), closing(open_db(DB)) as db:
        check_schema(db, module)
        summary(counts(db))
    print('VERIFY OK')


def preserve(state, desired, timer):
    require(inventory() == state, '原程序在预检后发生变化')
    folder = Path(tempfile.mkdtemp(prefix=PREFIX,dir=ROOT))
    print('备份目录', folder, flush=True)
    for key, data in state.items():
        if data is not None:
            (folder / key).write_bytes(data)
    snap = snapshot(folder/'accounts.db')
    summary(snap)
    record = dict(
        db=[DB.stat().st_dev, DB.stat().st_ino],
        before={k:digest(v) for k,v in state.items()},
        after={k:digest(v) for k,v in {**state, **desired}.items()},
        enabled=timer[0], active=timer[1], rows=snap)
    (folder/'backup.json').write_text(json.dumps(record, indent=2) + '\n')
    return folder


def previous(folder, state):
    require(folder.is_absolute() and folder.parent == ROOT and folder.name.startswith(PREFIX) and
            folder.resolve() == folder and folder.is_dir() and folder.stat().st_uid == os.geteuid() and
            not (stat.S_IMODE(folder.stat().st_mode) & 0o077), '请使用本机升级时生成的原始备份路径')
    manifest = json.loads(read(folder/'backup.json'))
    require(manifest['db'] == [DB.stat().st_dev, DB.stat().st_ino], '原数据库文件已变化')
    require({k:digest(v) for k,v in state.items()} == manifest['after'], '后续有新部署，不覆盖')
    restored = {key:read(folder/key) for key in state}
    require({k:digest(v) for k,v in restored.items()} == manifest['before'], '备份文件校验失败')
    require(all(restored[n] == state[n] for n in DEPENDENCIES), '其他模块已发生变化')
    require(restored[ENTRY] and hook(restored[ENTRY]) == state[ENTRY] and restored[ENTRY] != state[ENTRY],
            '请使用首次升级前的备份')
    return {k: restored[k] for k in PROGRAM}, (manifest['enabled'], manifest['active'])


def replace(path, data):
    check_path(path)
    if data is None:
        path.unlink(missing_ok=True)
        return
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as stream:
        tmp = Path(stream.name)
        try:
            stream.write(data)
            stream.flush()
            if path.exists():
                st = path.stat()
                os.fchown(stream.fileno(),st.st_uid,st.st_gid)
                mode = stat.S_IMODE(st.st_mode) & 0o777
            else:
                mode = 0o644
            os.fchmod(stream.fileno(),mode)
            os.fsync(stream.fileno())
            os.replace(tmp,path)
        finally:
            tmp.unlink(missing_ok=True)


def activate(wanted, timer):
    # Write the entry point last. Never overwrite unrelated code or replace accounts.db.
    for name in PROGRAM:
        if read(dest(name)) != wanted[name]:
            replace(dest(name), wanted[name])
    ctl('daemon-reload')
    ctl('start',SERVICE)
    if timer[0]:
        ctl('enable',TIMER)
    if timer[1]:
        ctl('start',TIMER)


def stop_timer():
    if enabled(TIMER):
        ctl('disable', '--now', TIMER)
    elif active(TIMER):
        ctl('stop', TIMER)
    if dest(JOB).exists():
        ctl('stop', JOB)


def maintenance(files, module, rollback=None):
    state, wanted = check(files, module)
    old_timer = enabled(TIMER), active(TIMER)
    new_timer = (True, True)
    if rollback:
        wanted, new_timer = previous(rollback, state)
    elif all(state[k] == wanted[k] for k in PROGRAM) and old_timer == new_timer:
        verify(files, module)
        print('DEPLOY OK  已安装相同版本，未重启')
        return
    changed = False
    try:
        stop_timer()
        ctl('stop', SERVICE)
        preserve(state, wanted, old_timer)
        if not rollback:
            with db_identity():
                migrate(DB, module)
        changed = True
        activate(wanted,new_timer)
        if rollback:
            health(15)
            live_check()
            require(all(read(dest(k)) == wanted[k] for k in PROGRAM), '代码回退未通过校验')
            print('ROLLBACK OK  已保留当前账户库和新增表')
        else:
            verify(files,module)
            print('DEPLOY OK')
    except BaseException:
        print('部署失败，正在恢复原程序及定时器。数据库不执行回写。', file=sys.stderr)
        if changed:
            stop_timer()
            ctl('stop', SERVICE)
            activate(state, old_timer)
        else:
            ctl('start', SERVICE)
            if old_timer[0]:
                ctl('enable', TIMER)
            if old_timer[1]:
                ctl('start', TIMER)
        require(active(SERVICE), '请检查 utauth 服务和备份目录')
        raise


def main():
    p = argparse.ArgumentParser()
    p.add_argument('action', choices=['list','check','deploy','verify','rollback-code'])
    p.add_argument('backup',type=Path,nargs='?')
    args = p.parse_args()
    require(bool(args.backup) == (args.action == 'rollback-code'), '只有手动回退需要提供备份目录')
    require(sys.version_info >= (3,9), '需要 Python 3.9 或以上')
    files, module = payload()
    if args.action == 'list':
        for key, data in files.items():
            print(sha(data),key)
        return
    require(os.geteuid() == 0, '请以 root 运行')
    os.umask(0o077)
    with LOCK.open('a') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        if args.action == 'check':
            check(files,module)
        elif args.action == 'verify':
            verify(files,module)
        else:
            maintenance(files,module,args.backup)


if __name__ == '__main__':
    try:
        main()
    except (RuntimeError, OSError, ValueError, sqlite3.Error, subprocess.SubprocessError) as exc:
        sys.exit('FAILED  ' + str(exc))
