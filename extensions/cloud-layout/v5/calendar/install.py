"""Ubuntu in-place calendar extension for UniTrading. This installer never opens the accounts DB for writing."""
import argparse
import ast
import fcntl
import getpass
import hashlib
import json
import os
from pathlib import Path
from datetime import date, datetime, timezone
from zoneinfo import ZoneInfo
import pwd
import shutil
import stat
import subprocess
import sys
import tempfile
import time
import zipfile
import warnings

import cme_sync as cme

APP = Path("/opt/utauth/service.py")
DB = Path("/var/lib/utauth/accounts.db")
WORKER = Path("/opt/unitrading-cme/cme_sync.py")
SECRET = Path("/etc/unitrading-cme/oauth")
UNIT = Path("/etc/systemd/system/unitrading-cme.service")
TIMER = UNIT.with_suffix(".timer")
FORCE = Path("/run/unitrading-cme.force")
BACKUPS = Path("/root/ut-cme-backups")
USER = "unitrading-cme"
SAFE = dict(PATH="/usr/sbin:/usr/bin:/sbin:/bin", LANG="C.UTF-8", HOME="/root")
BEGIN = "# BEGIN UNITRADING CME CALENDAR V1"
END = "# END UNITRADING CME CALENDAR V1"
ANCHOR = "@app.post(prefix+'<action>')"


def require(ok, msg):
    if not ok:
        raise RuntimeError(msg)


def payload():
    with zipfile.ZipFile(sys.argv[0]) as z:
        files = {name: z.read(name) for name in ("cme_sync.py", UNIT.name, TIMER.name, "route.inc")}
        require({k: sha(v) for k,v in files.items()} == json.loads(z.read("manifest.json")), "压缩包文件校验失败")
    compile(files[WORKER.name], WORKER.name, "exec")
    return files


def sha(data):
    return hashlib.sha256(data).hexdigest()


def inject(raw, route):
    """Insert just the new route. Preserve custom Hub, studio and account handlers byte for byte."""
    text = raw.decode()
    tree = ast.parse(text)
    require(text.count(ANCHOR)==1 and any(isinstance(n, ast.FunctionDef) and n.name=="handle"
            for n in tree.body), "无法识别现有 utauth 路由")
    require("prefix = '/ut/v1/'" in text and "app = Flask(__name__)" in text, "路由前缀或 Flask 应用不匹配")
    if BEGIN in text or END in text:
        require(text.count(BEGIN)==1 and text.count(END)==1, "现有日历扩展标记异常")
        a, b = text.index(BEGIN), text.index(END)+len(END)
        require(a < b and not text[b:text.index(ANCHOR)].strip() and b<=text.index(ANCHOR), "检测到定制的日历扩展")
        require(text[a:b] == route.decode().strip(), "已存在不同版本的日历扩展，保留原文件")
        return raw
    require("cme-calendar" not in text and "cme_calendar_v1" not in text, "存在同名路由，保留原文件")
    new = text.replace(ANCHOR, route.decode().strip()+"\n\n\n"+ANCHOR)
    compile(new, str(APP), "exec")
    return new.encode()


def system(*args, check=True, timeout=100):
    return subprocess.run(["systemctl",*args], check=check, env=SAFE, text=True,
                          stdout=subprocess.PIPE, timeout=timeout).stdout.strip()


def active(name):
    return system("is-active", name, check=False) == "active"


def regular(path):
    require(path.resolve()==path and not path.is_symlink(), "拒绝操作软链接 "+str(path))
    if path.exists():
        require(path.is_file() and path.stat().st_nlink == 1, "非常规文件 "+str(path))


def write(path, data, mode=0o644, owner=(0,0)):
    regular(path)
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as f:
        tmp = Path(f.name)
        try:
            f.write(data)
            f.flush()
            os.fchown(f.fileno(), *owner)
            os.fchmod(f.fileno(), mode)
            os.fsync(f.fileno())
            os.replace(tmp, path)
        finally:
            tmp.unlink(missing_ok=True)


def preflight(files):
    require(sys.version_info >= (3,10), "需要 Python 3.10 或更高版本")
    require(shutil.which("curl", path=SAFE["PATH"]), "需要 curl")
    require(active("utauth.service"), "请检查现有 utauth 服务状态")
    pid = int(system("show","-p","MainPID","--value","utauth.service"))
    proc = Path("/proc")/str(pid)
    require(pid>1 and (proc/"cwd").samefile(APP.parent) and (proc/"root").samefile("/"),
            "utauth 工作目录或运行环境不同")
    env = (proc/"environ").read_bytes().split(b"\0")
    require(all(v==b"UT_DB="+os.fsencode(DB) for v in env if v.startswith(b"UT_DB=")),
            "utauth 使用自定义数据库，请核对路径")
    for path in (APP, DB, WORKER, UNIT, TIMER, SECRET):
        regular(path)
    require(DB.is_file() and DB.stat().st_size>0, "未找到现有数据库，不会创建新库")
    with DB.open("rb") as f:
        require(f.read(16)==b"SQLite format 3\0", "数据库格式不匹配")
    require(0 < APP.stat().st_size < 2*1024*1024, "现有 service.py 异常")
    original = APP.read_bytes()
    new = inject(original, files["route.inc"])
    require(cme.STATE.resolve()==cme.STATE and BACKUPS.resolve()==BACKUPS, "日历目录不能使用软链接")
    if SECRET.exists():
        st = SECRET.stat()
        require(st.st_uid==0 and stat.S_IMODE(st.st_mode)==0o600, "凭据必须归 root 所有且权限为 0600")
    require(int(subprocess.check_output(["systemctl","--version"],env=SAFE).split()[1])>=247,
            "需要支持 LoadCredential 的 systemd")
    print("预检通过。识别到现有 utauth 和 SQLite，保留社区扩展和数据库。", flush=True)
    return original,new


def make_user():
    try:
        entry = pwd.getpwnam(USER)
    except KeyError:
        subprocess.run(["useradd","--system","--user-group","--no-create-home","--home-dir",
                        str(cme.STATE),"--shell","/usr/sbin/nologin",USER],check=True,env=SAFE)
        entry = pwd.getpwnam(USER)
    require(entry.pw_uid!=0 and entry.pw_shell.endswith("/nologin") and entry.pw_dir==str(cme.STATE),
            "发现同名的其他系统账户")
    if cme.STATE.exists():
        require(cme.STATE.stat().st_uid==entry.pw_uid, "日历目录所有者异常")
    return entry


def credentials():
    require(sys.stdin.isatty(), "请在服务器交互终端输入凭据")
    try:
        with warnings.catch_warnings():
            warnings.simplefilter("error",getpass.GetPassWarning)
            key = getpass.getpass("CME OAuth API ID（输入隐藏）> ").strip()
            password = getpass.getpass("CME API Password（输入隐藏）> ")
    except (getpass.GetPassWarning,EOFError):
        raise RuntimeError("当前终端无法隐藏输入。请使用交互式终端。") from None
    cme.Client(key, password)
    return json.dumps(dict(api_id=key,password=password)).encode()


def sync():
    print("正在分批同步 CME 生产数据，请等待。进度可在另一终端用 journalctl -fu unitrading-cme 查看。", flush=True)
    try:
        FORCE.touch(mode=0o600)
        system("start",UNIT.name,timeout=1230)
    except subprocess.SubprocessError:
        raise RuntimeError("同步未通过。请查看 journalctl -u unitrading-cme -n 15 --no-pager") from None
    finally:
        FORCE.unlink(missing_ok=True)
    return validate()


def validate():
    path = cme.STATE/"active.bin"
    regular(path)
    require(path.is_file() and path.stat().st_size<=2*1024*1024, "没有可用日历")
    data = path.read_bytes()
    obj = cme.decode(data)
    print("本机日历", data[:12].decode(), len(cme.TARGETS), "个代码，",len(obj["groups"]),"套时段。")
    for group in obj["groups"]:
        days = group["days"]
        print(cme.parse_ymd(days[0][0]), "至", cme.parse_ymd(days[-1][0]), " ".join(group["products"]))
    return data


def inspect_day(data, day):
    zone = ZoneInfo("Asia/Shanghai")
    def at(ms):
        return datetime.fromtimestamp(ms//1000, timezone.utc).astimezone(zone).strftime("%Y-%m-%d %H:%M:%S")
    print("CME 交易日",day,"各段北京时间，显示到最后一秒（左闭右开）")
    for group in cme.decode(data)["groups"]:
        row = next((d for d in group["days"] if d[0]==cme.ymd(day)),None)
        print(" ".join(group["products"]))
        if not row:
            print("  未找到该交易日标签。请检查覆盖边界及相邻交易日的跨日时段。")
            continue
        for a,b in zip(row[1::2],row[2::2]):
            print(" ",at(a),"至",at(b-1))


def verify_https(data):
    # Check the installed Flask route through this host's Caddy with normal TLS verification.
    url = "https://unitrading.online/ut/v1/cme-calendar"
    for body, expected in ((b"",data),(data[:64],b"SAME")):
        for i in range(12):
            result = subprocess.run(["curl","-q","--noproxy","*","--resolve","unitrading.online:443:127.0.0.1",
                "--silent","--max-time","5","--fail","--max-filesize","2097152",
                "-H","Content-Type: application/octet-stream","--data-binary","@-",url],
                env=SAFE, input=body, capture_output=True,timeout=9)
            if result.returncode==0 and result.stdout==expected:
                break
            if i<11:
                time.sleep(1)
        else:
            raise RuntimeError("本机 HTTPS 回读失败，请核对 Caddy 是否转发 POST /ut/v1/cme-calendar")
    require(active("utauth.service"),"utauth 服务异常")
    print("PASS  本机 HTTPS 已核对全量日历及 SAME 响应。")


def targets():
    return [APP, WORKER, UNIT, TIMER, SECRET] + [cme.STATE/n for n in ("active.bin","previous.bin","checked")]


def backup(new):
    BACKUPS.mkdir(mode=0o700,exist_ok=True)
    require(BACKUPS.stat().st_uid==0 and stat.S_IMODE(BACKUPS.stat().st_mode)==0o700,
            "备份目录应归 root 所有且权限为 0700")
    root=Path(tempfile.mkdtemp(dir=BACKUPS,prefix=time.strftime("%Y%m%d-%H%M%S-")))
    info={"app":sha(new),"timer":TIMER.exists() and active(TIMER.name),"enabled":TIMER.exists() and system("is-enabled",TIMER.name,check=False)=="enabled",
          "files":{}}
    for p in targets():
        regular(p)
        if p.exists():
            s=p.stat()
            require(s.st_size <= 3*1024*1024, "文件大小异常 "+p.name)
            raw=p.read_bytes()
            info["files"][p.name]=[stat.S_IMODE(s.st_mode),s.st_uid,s.st_gid,sha(raw)]
            write(root/p.name,raw,0o600)
    write(root/"restore.json",json.dumps(info).encode(),0o600)
    print("已备份程序与日历到",root,"。备份只允许 root 访问。")
    return root


def restore(root):
    require(root.parent==BACKUPS and root.resolve()==root and root.stat().st_uid==0 and
            stat.S_IMODE(root.stat().st_mode)==0o700, "非法备份目录")
    info=json.loads((root/"restore.json").read_bytes())
    old=info["files"]
    for name,(_,_,_,digest) in old.items():
        require(sha((root/name).read_bytes())==digest,"备份内容已变化")
    current=sha(APP.read_bytes())
    require(current in (info["app"],old[APP.name][3]), "service.py 已被其他升级修改，未覆盖后续改动")
    if TIMER.exists():
        system("disable","--now",TIMER.name,check=False)
    if UNIT.exists():
        system("stop",UNIT.name,check=False)
    for p in reversed(targets()):
        regular(p)
        if p.name not in old:
            p.unlink(missing_ok=True)
        else:
            mode,uid,gid,digest=old[p.name]
            if p==APP and current==digest:
                continue
            write(p,(root/p.name).read_bytes(),mode,(uid,gid))
    system("daemon-reload")
    if current!=old[APP.name][3]:
        system("restart","utauth.service")
    if info["enabled"]:
        system("enable",TIMER.name)
    if info["timer"]:
        system("start",TIMER.name)
    require(active("utauth.service"),"恢复后 utauth 未运行，请检查服务日志")
    (root/"restored").touch()
    print("已恢复升级前的程序与日历，未替换数据库。")


def install(files, old, new, rotate):
    secret = credentials() if rotate or not SECRET.exists() else None
    make_user()
    WORKER.parent.mkdir(mode=0o755,exist_ok=True)
    SECRET.parent.mkdir(mode=0o700,exist_ok=True)
    for path in (WORKER.parent,SECRET.parent):
        require(path.stat().st_uid==0 and not path.stat().st_mode & 0o022, "程序或密钥目录权限异常")
    WORKER.parent.chmod(0o755)
    SECRET.parent.chmod(0o700)
    require(not UNIT.exists() or system("is-active",UNIT.name,check=False) in ("inactive","failed"), "同步正在运行，请稍后操作")
    bak=backup(new)
    try:
        if TIMER.exists():
            system("stop",TIMER.name)
        if secret is not None:
            write(SECRET,secret,0o600)
        for path in (WORKER,UNIT,TIMER):
            write(path,files[path.name])
        system("daemon-reload")
        data=sync()
        require(APP.read_bytes()==old,"有其他升级同时修改了 service.py")
        if old!=new:
            st=APP.stat()
            write(APP,new,stat.S_IMODE(st.st_mode),(st.st_uid,st.st_gid))
            system("restart","utauth.service")
        verify_https(data)
        system("enable","--now",TIMER.name)
        require(active(TIMER.name),"定时器启动失败")
        (bak/"success").touch()
        print("PASS  升级完成，定时同步已启用。")
    except BaseException:
        print("本次升级未完成，尝试恢复升级前版本。",file=sys.stderr)
        restore(bak)
        raise


def main():
    parser=argparse.ArgumentParser(description="UniTrading CME 日历升级，保留原数据库")
    parser.add_argument("action",choices=["check","install","status","sync","rollback"])
    parser.add_argument("--date",type=date.fromisoformat,help="按 CME 交易日查看分段北京时间，如 2026-11-27")
    parser.add_argument("--rotate",action="store_true",help="安装时重新输入 CME 凭据")
    args=parser.parse_args()
    require(os.geteuid()==0,"请使用 sudo python3 运行")
    os.umask(0o077)
    with open("/run/ut-cme-upgrade.lock","a") as lock:
        fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
        if args.action=="rollback":
            roots=[p for p in BACKUPS.glob("*") if (p/"success").exists() and not (p/"restored").exists()]
            require(roots,"没有可回退的成功升级")
            restore(max(roots,key=lambda p:(p/"success").stat().st_mtime_ns))
            return
        files=payload()
        old,new=preflight(files)
        if args.action=="install":
            install(files,old,new,args.rotate)
        if args.action in ("status","sync"):
            require(new==old and WORKER.is_file(),"日历扩展尚未安装")
            data=sync() if args.action=="sync" else validate()
            if args.date:
                inspect_day(data,args.date)
            verify_https(data)
            require(active(TIMER.name),"日历定时器未启用")
            print("最近一次成功检查（UTC）",time.strftime("%Y-%m-%d %H:%M:%S",
                  time.gmtime(int((cme.STATE/"checked").read_text()))))
            print("PASS  定时器运行中。")


if __name__=="__main__":
    try:
        main()
    except KeyboardInterrupt:
        sys.exit("已取消。")
    except (OSError,ValueError,RuntimeError,cme.CheckError,subprocess.SubprocessError,SyntaxError) as e:
        sys.exit("未完成。"+str(e))
