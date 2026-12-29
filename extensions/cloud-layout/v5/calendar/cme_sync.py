#!/usr/bin/env python3
"""UniTrading CME sync. Only this background worker needs the CME credentials.
Reference data v3: https://cmegroupclientsite.atlassian.net/wiki/spaces/EPICSANDBOX/pages/457217339
"""
import argparse
import base64
import http.client
import json
import os
import re
import socket
import ssl
import sys
import urllib.error
import urllib.request
from datetime import datetime, timezone, date, timedelta
from collections import Counter, defaultdict
import gzip
import io
import zlib
import tempfile
import fcntl
from zoneinfo import ZoneInfo
from pathlib import Path
from urllib.parse import urlencode
import hashlib
import time


class CheckError(Exception):
    pass


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None  # 防止将 Authorization 转发到其他地址


def request_json(stage, url, authorization, data=None):
    headers = {"Accept": "application/json", "Authorization": authorization}
    if data is not None:
        headers["Content-Type"] = "application/x-www-form-urlencoded"
    req = urllib.request.Request(url, data=data, headers=headers)
    host = req.host
    try:
        with urllib.request.build_opener(NoRedirect()).open(req, timeout=40) as response:
            if response.status != 200:
                raise CheckError(f"{stage} HTTP {response.status}，未取得预期结果。")
            limit = 256 * 1024 if data is not None else 16 * 1024 * 1024
            body = response.read(limit + 1)
            if len(body) > limit:
                raise CheckError(f"{stage} 响应超过大小限制。请检查分页。")
    except urllib.error.HTTPError as err:
        code = err.code
        err.close()
        hints = {
            400: "请核对 OAuth 配置。" if data is not None else "请检查分页参数 page 和 size。",
            401: "请核对 API ID、API 专用密码和所属环境。" if data is not None else
                 "令牌被拒绝。请确认所属环境和 Reference Data 接入状态。",
            403: "请核对该环境的访问权限和服务器出口网络策略。",
            404: "请核对服务地址及代理路由。",
            407: "请检查服务器的 HTTPS 代理认证。",
            429: "请求被限流，请稍后重试。",
        }
        hint = hints.get(code, "服务暂时异常，请稍后重试。" if code >= 500 else
                         "已阻止重定向，请检查代理。" if 300 <= code < 400 else "请检查 CME 接入状态。")
        if code == 401 and data is None:
            raise Unauthorized(f"{stage} HTTP 401。{hint}") from None
        if code == 502:
            hint = "请检查分页或稍后重试。"
        raise CheckError(f"{stage} HTTP {code}。{hint}") from None
    except (OSError, http.client.HTTPException) as exc:
        cause = getattr(exc, "reason", exc)
        if isinstance(cause, socket.gaierror):
            hint = "DNS 解析失败，请检查服务器的域名解析。"
        elif isinstance(cause, ssl.SSLError):
            hint = "TLS 验证或握手失败，请核对系统时间、CA 证书和代理。"
        elif isinstance(cause, (socket.timeout, TimeoutError)):
            hint = "访问超时，请检查出站 HTTPS 443 及网络。"
        else:
            hint = "连接失败，请检查出站 HTTPS 443、代理及网络。"
        raise CheckError(f"{stage} {host} {hint}") from None
    try:
        return json.loads(body), len(body)
    except (ValueError, UnicodeError, RecursionError):
        raise CheckError(f"{stage} HTTP 200，但内容不是有效 JSON。请检查网关或代理。") from None


KINDS = {"preopen", "open", "paused", "pcp", "closed", "nocancelperiod"}
TIME_RE = re.compile(
    r"(?P<day>\d{5,8}|\d{1,4}[-/.]\d{1,2}[-/.]\d{2,4})[T -]+"
    r"(?P<h>\d{1,2}):(?P<m>\d{2})(?::(?P<s>\d{2})(?:[.,](?P<f>\d{1,9}))?)?"
    r"\s*(?P<zone>Z|UTC|GMT|[+-]\d{2}:?\d{2})?", re.ASCII | re.I
)


def dates(raw, event=False):
    """tradingDate 采用文档的月日年。对紧凑的八位事件日期同时检查两版文档。"""
    out = set()

    def add(y, m, d):
        try:
            if 2000 <= int(y) <= 2099:
                out.add(date(int(y), int(m), int(d)))
        except (TypeError, ValueError):
            pass

    if isinstance(raw, list) and len(raw) == 3 and all(type(x) is int for x in raw):
        add(*raw)
        return out
    val = str(raw).strip()
    if not event:
        # 交易日只保留日历标签，不进行跨时区换日。
        match = TIME_RE.fullmatch(val)
        if match:
            val = match["day"]
    if re.fullmatch(r"[0-9]{5,8}", val):
        if len(val) in (5, 7):
            val = "0" + val
        if len(val) == 8 and val.startswith("20"):
            add(val[:4], val[4:6], val[6:])
        if not out:
            year = val[4:] if len(val) == 8 else "20" + val[4:]
            add(year, val[:2], val[2:4])
            if event and len(val) == 8:
                add(year, val[2:4], val[:2])
    elif re.fullmatch(r"[0-9]{1,4}[-/.][0-9]{1,2}[-/.][0-9]{2,4}", val):
        a, b, c = re.split(r"[-/.]", val)
        if len(a) == 4:
            add(a, b, c)
        else:
            year = c if len(c) == 4 else "20" + c
            add(year, a, b)
            if event and "/" not in val:
                add(year, b, a)
    return out


def parse_time(raw, trade):
    """返回 ISO UTC 时间和解析说明。诊断时只接受交易日前后七天内唯一可行的候选。"""
    text = str(raw).strip()
    parsed = set()
    note = ""
    if re.fullmatch(r"[0-9]{10}|[0-9]{13}", text):
        sec, ms = divmod(int(text), 1000) if len(text) == 13 else (int(text), 0)
        parsed.add(datetime(1970, 1, 1, tzinfo=timezone.utc) + timedelta(seconds=sec, milliseconds=ms))
        note = "按 Unix 时间戳解读"
    else:
        match = TIME_RE.fullmatch(text)
        if not match:
            return None, "事件时间格式"
        z = (match["zone"] or "").upper()
        if z in ("Z", "GMT", "UTC", ""):
            tz = timezone.utc
            if not z:
                note = "原值未写偏移，按 CME 文档采用 UTC"
        else:
            hh, mm = int(z[1:3]), int(z[-2:])
            if hh >= 24 or mm >= 60:
                return None, "偏移量无效"
            tz = timezone((1 if z[0] == "+" else -1) * timedelta(hours=hh, minutes=mm))
        fraction = (match["f"] or "").ljust(6, "0")
        if len(fraction) > 6 and fraction[6:].strip("0"):
            return None, "事件精度超出微秒"
        try:
            for d in dates(match["day"], event=True):
                stamp = datetime(d.year, d.month, d.day, int(match["h"]), int(match["m"]),
                                 int(match["s"] or 0), int(fraction[:6]), tzinfo=tz)
                parsed.add(stamp.astimezone(timezone.utc))
        except (OverflowError, ValueError):
            return None, "事件时分秒无效"
    if not parsed:
        return None, "事件日期无效"
    possible = [t for t in parsed if abs((t.date() - trade).days) <= 7]
    if len(possible) != 1:
        return None, "日期顺序不明或超出诊断窗口"
    return possible[0].isoformat().replace("+00:00", "Z"), note


SCHEDULES = "tradingSchedules"
PRODUCTS = "products"
EXCHANGES = {"XCME":"CME", "XCBT":"CBOT", "XNYM":"NYMEX", "XCEC":"COMEX"}
VENUES = {**EXCHANGES, **{name:name for name in EXCHANGES.values()}, "CBT":"CBOT"}
class Unauthorized(CheckError):
    pass


class Client:
    def __init__(self, api_id, password):
        if not api_id.startswith("API_") or ":" in api_id or not password:
            raise CheckError("需要生产环境 OAuth API ID 和专用密码。")
        self.basic = base64.b64encode((api_id + ":" + password).encode()).decode("ascii")
        self.auth = "auth.cmegroup.com"
        self.data = "refdata.api.cmegroup.com"
        self.until = 0
        self.earliest = 0

    def authorize(self):
        obj, _ = request_json("OAuth", f"https://{self.auth}/as/token.oauth2",
                              "Basic " + self.basic, b"grant_type=client_credentials")
        token = obj.get("access_token") if isinstance(obj, dict) else None
        if not isinstance(token, str) or not re.fullmatch(r"[!-~]+", token):
            raise CheckError("OAuth 未返回有效令牌。")
        ttl = str(obj.get("expires_in", 300))
        self.until = time.monotonic() + max(1, (int(ttl) if ttl.isdigit() else 300) - 45)
        self.bearer = "Bearer " + token

    def read(self, resource, page, size):
        params = {"page":page, "size":size}
        if resource == PRODUCTS:
            params["globexEligible"] = "Y"
        url = f"https://{self.data}/refdata/v3/{resource}?" + urlencode(params)
        for attempt in range(2):
            if time.monotonic() >= self.until:
                self.authorize()
            time.sleep(max(0, self.earliest - time.monotonic()))
            self.earliest = time.monotonic() + 0.55
            try:
                return request_json(f"{resource} page={page}", url, self.bearer)
            except Unauthorized:
                if attempt:
                    raise
                self.until = 0


def number(meta, *keys):
    for key in keys:
        val = meta.get(key)
        if type(val) is int or (isinstance(val, str) and re.fullmatch(r"[0-9]{1,12}", val)):
            return int(val)
    return None


def metadata(page):
    if not isinstance(page, dict):
        return None, None, None
    for key in ("_metadata", "page", "metadata", "pagination", "meta", None):
        meta = page.get(key) if key else page
        if not isinstance(meta, dict):
            continue
        pages = number(meta, "totalPages", "pageCount")
        total = number(meta, "totalElements", "totalRecords", "totalItems")
        idx = number(meta, "number", "pageNumber", "page")
        if total is not None or pages is not None:
            return idx, pages, total
    return None, None, None


def rows_in(page, resource):
    block = page.get("_embedded", page) if isinstance(page, dict) else page
    if isinstance(block, list):
        return block
    if isinstance(block, dict):
        for k in (resource, resource[:-1]+"List", "content", "data", "items", "results"):
            if isinstance(block.get(k), list):
                return block[k]
        fields = ("marketEventsByDate",) if resource == SCHEDULES else ("globexGroupCode","globexProductCode","securityType")
        possibilities = [v for v in block.values() if isinstance(v, list) and v and
                         isinstance(v[0], dict) and any(f in v[0] for f in fields)]
        if len(possibilities) == 1:
            return possibilities[0]
    raise CheckError(f"{resource} 无法识别记录列表。未把未知结构当成空日历。")


def walk(client, resource, size, examine):
    seen, seen_rows = set(), set()
    pages = total = None
    downloaded = count = 0
    i = 0
    while True:
        page, length = client.read(resource, i, size)
        idx, p, n = metadata(page)
        records = rows_in(page, resource)
        if i == 0:
            pages, total = p, n
            if pages is None and n == len(records) and idx == 0:
                pages = 1
            if not pages or not total or pages > 5000 or pages > total or idx is None:
                raise CheckError(f"{resource} 首次读取 {len(records)} 项。分页元数据不完整或超出安全范围"
                                 f" (number={idx}, totalPages={p}, totalElements={n})，无法确认已读全。")
        if idx != i or (p != pages and not (p is None and pages == 1)) or n != total:
            raise CheckError(f"{resource} 分页不一致或源数据在变化。期望 page={i}，收到 {idx}。请稍后重试。")
        if not records or not all(isinstance(r, dict) for r in records):
            raise CheckError(f"{resource} page={i} 为空或结构异常。")
        fingerprint = hashlib.sha256(json.dumps(records, separators=(",",":"), sort_keys=True).encode()).digest()
        if fingerprint in seen:
            raise CheckError(f"{resource} page={i} 与先前页面重复，已停止。")
        seen.add(fingerprint)
        for row in records:
            # 不以交易所内部 tradingScheduleId 作为分组或映射依据。
            if resource == PRODUCTS:
                key = row.get("productGuid") or row.get("productGuidInt")
            else:
                key = None
            if not isinstance(key, (int, str)) or not key:
                key = hashlib.sha256(json.dumps(row, separators=(",",":"), sort_keys=True).encode()).digest()
            if key in seen_rows:
                raise CheckError(f"{resource} page={i} 检出重复记录，不能确认分页完整。")
            seen_rows.add(key)
            examine(row)
        count += len(records)
        downloaded += length
        i += 1
        if i == pages:
            print(f"  {resource}  {i}/{pages} 页，{count}/{total} 项", flush=True)
        if i >= pages:
            break
    if count != total:
        raise CheckError(f"{resource} 记录总数不符，读到 {count}，应有 {total}。")
    return {"pages":pages, "records":count, "json_bytes":downloaded}


def textval(raw):
    return str(raw).strip() if isinstance(raw, (str, int)) and not isinstance(raw, bool) else ""


def codes(raw):
    if isinstance(raw, list):
        return set().union(*(codes(v) for v in raw))
    if isinstance(raw, dict):
        for key in ("globexGroupCode","applicableGlobexGroupCode","groupCode","code","value"):
            if key in raw:
                return codes(raw[key])
        return set()
    val = textval(raw)
    if val.startswith("[") and val.endswith("]"):
        try:
            return codes(json.loads(val))
        except (ValueError, RecursionError):
            val = val[1:-1]
    return {v.strip() for v in re.split("[,;|]", val) if v.strip()}



# Ordinary outright futures only. Resolve the current group from /products each run.
ROOTS = {"CME":"ES MES NQ MNQ RTY M2K 6A 6B 6C 6E 6J 6N 6S",
         "CBOT":"YM MYM ZN ZC","NYMEX":"CL QM MCL","COMEX":"GC MGC SI SIL"}
TARGETS = frozenset(ex+":"+s for ex, syms in ROOTS.items() for s in syms.split())
DAY = 86_400_000
ZONE = ZoneInfo("America/Chicago")
STATE = Path("/var/lib/unitrading-cme")


def require(ok, msg):
    if not ok:
        raise CheckError(msg)


def ymd(d):
    return d.year * 10000 + d.month * 100 + d.day


def parse_ymd(n):
    return date(n//10000, n//100 % 100, n % 100)


def series(row):
    # Opening events may occur on the prior civil day. Do not use the timestamp as
    # the trade date. Interruptions can produce multiple intervals on one trade date.
    rows = row.get("marketEventsByDate")
    if isinstance(rows, dict):
        rows = [rows]
    require(isinstance(rows,list) and rows, "日历没有日期列表")
    times = {}
    for item in rows:
        ds = dates(item.get("tradingDate"))
        require(len(ds)==1, "无法解析交易日")
        trade = ds.pop()
        require(trade not in times, "交易日重复")
        events = times[trade] = []
        entries = item.get("marketEvents")
        if isinstance(entries, dict):
            entries = [entries]
        require(isinstance(entries,list) and entries, "交易日缺少事件")
        for event in entries:
            kind = re.sub(r"[-_ ]", "", textval(event.get("marketEventType")).lower())
            stamp, _ = parse_time(event.get("marketEventTime"), trade)
            require(kind in KINDS and stamp, "事件格式异常")
            dt = datetime.fromisoformat(stamp.replace('Z','+00:00'))
            instant = int(dt.timestamp())*1000 + dt.microsecond//1000
            events.append((instant,kind))
    result = []
    for trade in sorted(times):
        intervals = [ymd(trade)]
        opened = None
        # At a shared instant a close applies before a new open.
        for at, kind in sorted(times[trade],key=lambda e:(e[0],e[1]=='open')):
            if kind == "open":
                require(opened is None, "开盘事件缺少对应结束状态")
                opened = at
            elif opened is not None:
                # Every known event starts its next market state. A holiday can
                # switch directly to preopen; matching resumes only at open.
                require(at > opened, "交易时间区间为空")
                intervals.extend([opened,at])
                opened = None
        if opened is not None:
            require(trade == max(times), "日历中间有未配对开盘")
            continue  # never extrapolate an incomplete tail
        if len(intervals)>1:
            result.append(intervals)
    return result


def check_days(days, today):
    require(90 <= len(days) <= 4100, "可用交易日过少或超限")
    require(parse_ymd(days[0][0]) <= today - timedelta(days=30) and
            parse_ymd(days[-1][0]) >= today + timedelta(days=14), "当前日期覆盖不足")
    prev, end = None, None
    for item in days:
        day = parse_ymd(item[0])
        require((prev is None or 0 < (day-prev).days <= 7) and day.weekday()<5,
                "交易日倒序、周末标签或长缺口")
        require(3 <= len(item) <= 33 and len(item)%2==1, "分段数异常")
        for start, stop in zip(item[1::2],item[2::2]):
            require(0 < stop-start <= 2*DAY and (end is None or start>=end),
                    "交易区间长度异常或重叠")
            require(0 <= (day-datetime.fromtimestamp(start/1000,ZONE).date()).days <= 6 and
                    datetime.fromtimestamp((stop-1)/1000,ZONE).date()<=day, "时段与交易日冲突")
            end = stop
        require(datetime.fromtimestamp((end-1)/1000,ZONE).date()==day, "交易日结束日期冲突")
        prev = day


def collect(client, today, prior=None):
    products = defaultdict(set)
    def product(row):
        if textval(row.get("securityType")).upper()!="FUT" or textval(row.get("globexEligible")).upper() in ("N","FALSE","0"):
            return
        venue = VENUES.get(textval(row.get("exchangeGlobex") or row.get("exchangeClearing")).upper())
        key = (venue or "")+":"+textval(row.get("globexProductCode"))
        if key in TARGETS:
            products[key].add(textval(row.get("globexGroupCode")))
    walk(client,PRODUCTS,250,product)
    bad = sorted(k for k in TARGETS if len(products[k])!=1 or "" in products[k])
    require(not bad, "产品缺少唯一组代码 "+",".join(bad))
    needed = set.union(*products.values())
    groups = {}
    def calendar(row):
        match = needed.intersection(codes(row.get("applicableGlobexGroupCodes")))
        if not match:
            return
        try:
            intervals = series(row)
            check_days(intervals,today)
        except CheckError as exc:
            raise CheckError("组代码 "+",".join(sorted(match))+" "+str(exc)) from None
        for group in match:
            require(group not in groups, "同一组命中多套日历")
            groups[group] = intervals
    walk(client,SCHEDULES,5,calendar)
    require(set(groups)==needed, "有产品组未命中日历")
    old = {p:g["days"] for g in (prior or {}).get("groups",[]) for p in g["products"]}
    unique = {}
    for key in sorted(TARGETS):
        days = groups[next(iter(products[key]))]
        if key in old:
            prev = old[key]
            # Preserve past local history that has rolled off the API. Never restore future rows.
            require((parse_ymd(days[-1][0])-parse_ymd(prev[-1][0])).days >= -7, "新日历尾部明显缩短")
            cutoff = min(days[0][0],ymd(today))
            keep = [d for d in prev if ymd(today-timedelta(days=3653)) <= d[0] < cutoff]
            days = keep + days
        check_days(days,today)
        signature = tuple(map(tuple,days))
        unique.setdefault(signature,{"products":[],"days":days})["products"].append(key)
    return {"schema":1,"groups":list(unique.values())}


def encode(payload):
    raw = json.dumps(payload,sort_keys=True,separators=(',',':')).encode('ascii')
    require(len(raw)<=6*1024*1024,"日历数据超限")
    packet = hashlib.sha256(raw).hexdigest().encode()+b'\n'+gzip.compress(raw,compresslevel=6,mtime=0)
    require(len(packet)<=2*1024*1024,"日历压缩长度超限")
    return packet


def decode(packet):
    require(85 < len(packet) <= 2*1024*1024,"本地日历大小异常")
    with gzip.GzipFile(fileobj=io.BytesIO(packet[65:])) as stream:
        raw = stream.read(6*1024*1024+1)
    require(len(raw)<=6*1024*1024, "本地日历解压超限")
    require(packet[64:65]==b'\n' and hashlib.sha256(raw).hexdigest().encode()==packet[:64], "本地日历摘要不符")
    data = json.loads(raw)
    require(data["schema"]==1 and {p for g in data["groups"] for p in g["products"]}==TARGETS and
            sum(len(g["products"]) for g in data["groups"])==len(TARGETS),
            "本地日历品种版本不符")
    return data


def atomic(path, data):
    tmp = None
    try:
        with tempfile.NamedTemporaryFile(dir=path.parent,delete=False) as f:
            tmp=Path(f.name)
            f.write(data)
            os.fchmod(f.fileno(),0o644)
            f.flush()
            os.fsync(f.fileno())
        os.replace(tmp,path)
    finally:
        if tmp is not None:
            tmp.unlink(missing_ok=True)


def near_exception(data,today):
    # Compare each product family's normal weekday duration with the next week.
    def duration(row):
        return tuple(b-a for a,b in zip(row[1::2], row[2::2]))
    for series in data["groups"]:
        days = {row[0]:row for row in series["days"]}
        normal = Counter(duration(row) for row in days.values()).most_common(1)[0][0]
        for n in range(8):
            d=today+timedelta(days=n)
            if d.weekday()<5 and (ymd(d) not in days or duration(days[ymd(d)]) != normal):
                return True
    return False


def publish(root, factory, now, force):
    today=datetime.fromtimestamp(now,ZONE).date()
    file=root/'active.bin'
    before = previous = None
    for candidate in (file, root/'previous.bin'):
        if not candidate.exists():
            continue
        try:
            require(candidate.is_file() and not candidate.is_symlink() and
                    candidate.stat().st_size<=2*1024*1024, "本地日历文件异常")
            body = candidate.read_bytes()
            previous = decode(body)
            before = body
            if candidate != file:
                atomic(file, body)
                force = True
            break
        except (CheckError, ValueError, TypeError, KeyError, OSError, EOFError, zlib.error):
            print("本地日历校验失败，跳过",candidate.name)
    local = datetime.fromtimestamp(now, ZONE)
    if not force and previous and ((local.weekday()==4 and local.hour>=22) or
                                  (local.weekday()==5 and local.hour<19)):
        print("维护窗口，保留当前日历。")
        return
    marker=root/'checked'
    if previous and not force and marker.is_file():
        period=5 if near_exception(previous,today) else 23
        try:
            if 0 <= now-int(marker.read_text()) < period*3600:
                return
        except (ValueError, OSError):
            pass
    result=collect(factory(),today,previous)
    packet=encode(result)
    if not before or before[:64]!=packet[:64]:
        if before:
            atomic(root/'previous.bin',before)
        atomic(file,packet)
        action="已发布"
    else:
        action="无变化"
    atomic(marker,str(int(now)).encode())
    print(f"{action} {packet[:12].decode()}，{len(TARGETS)} 个期货代码，{len(result['groups'])} 套时段，{len(packet)} 字节。")


def main():
    p=argparse.ArgumentParser()
    p.add_argument('--force', action='store_true')
    args=p.parse_args()
    def factory():
        secret=Path(os.environ["CREDENTIALS_DIRECTORY"])/'oauth'
        obj=json.loads(secret.read_bytes())
        return Client(obj["api_id"],obj["password"])
    with open(STATE/'sync.lock','a') as lock:
        fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
        publish(STATE,factory,int(time.time()),args.force or Path("/run/unitrading-cme.force").is_file())


if __name__=='__main__':
    try:
        main()
    except CheckError as exc:
        sys.exit("日历未发布。"+str(exc))
    except Exception as exc:
        sys.exit("日历未发布，保留原版本。"+type(exc).__name__)
