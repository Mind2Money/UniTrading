"""Offline tests only. No production credentials or exchange data required."""
from datetime import date, datetime, time, timedelta, timezone
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import cme_sync as c
import build
import install

HERE=Path(__file__).resolve().parent
TODAY=date(2026,12,26)
NOW=int(datetime(2026,12,26,12,tzinfo=timezone.utc).timestamp())
GROUPS={"MES":"MS","MNQ":"NQ","RTY":"RY","M2K":"RY","MYM":"YM","QM":"CL","MCL":"CL",
        "MGC":"GC","SIL":"SI"}
FAMILIES=("ES NQ MS RY YM","CL","GC SI","ZN","ZC","6A 6B 6C 6E 6J 6N 6S")


def event(day, hour, minute, kind):
    dt=datetime.combine(day,time(hour,minute),tzinfo=c.ZONE).astimezone(timezone.utc)
    return {"marketEventType":kind,"marketEventTime":dt.strftime("%m/%d/%Y %H:%M:%S.000Z")}


# The operator's PROD sample, shown in Beijing time. The date label belongs
# to CME. No paused event between the two trading periods on this holiday.
def thanksgiving(n):
    if n==4:
        values=[("preopen","26 06:45"), ("open","27 22:30"), ("closed","28 02:05")]
    else:
        stop=("02:00","03:30","03:30","02:00","","06:00")[n]
        close="02:15" if n in (0,3) else "03:45"
        values=[("preopen","26 06:45"),("open","26 07:00"),("preopen","27 "+stop),
                ("open","27 07:00"),("closed","28 "+close)]
    def raw(value):
        t=datetime.strptime("2026-11-"+value,"%Y-%m-%d %H:%M").replace(tzinfo=c.ZoneInfo("Asia/Shanghai"))
        return t.astimezone(timezone.utc).strftime("%m/%d/%Y %H:%M:%S.000Z")
    return [{"marketEventType":kind,"marketEventTime":raw(value)} for kind,value in values]


def sample(n, offset=0):
    result=[]
    start=date(2026,1,5)
    for i in range(offset,416):
        d=start+timedelta(days=i)
        if d.weekday()>4 or d in (date(2026,11,26),date(2026,12,25)):
            continue
        e=[]
        prev=d-timedelta(days=1)
        e.extend([event(prev,16,45,"preopen"),event(prev,16,59,"noCancelPeriod"),event(prev,17,0,"open")])
        if n==4:
            e.extend([event(d,7,45,"paused"),event(d,8,30,"open")])
        e.extend([event(d,12 if d in (date(2026,11,27),date(2026,12,24)) else 15,15 if d==date(2026,11,27) else 54+n,"pcp"),
                  event(d,16,0,"closed")])
        if d==date(2026,11,27):
            e=thanksgiving(n)
        result.append({"tradingDate":d.strftime("%m-%d-%y"),"marketEvents":e[::-1]})
    return result


class Feed:
    def __init__(self, offset=0):
        mic={v:k for k,v in c.EXCHANGES.items()}
        self.products=[]
        for key in sorted(c.TARGETS):
            ex,code=key.split(":")
            self.products.append(dict(globexProductCode=code, globexGroupCode=GROUPS.get(code,code),
                                      securityType="FUT",exchangeGlobex=mic[ex]))
        self.products += [dict(self.products[0],securityType="OOF")]
        self.rows=[dict(tradingScheduleId=999-n, applicableGlobexGroupCodes=g.split(),
                        marketEventsByDate=sample(n,offset)) for n,g in enumerate(FAMILIES)]
        self.rows.insert(0,dict(applicableGlobexGroupCodes=["$M"],marketEventsByDate=[]))

    def read(self,resource,page,size):
        rows=self.products if resource==c.PRODUCTS else self.rows
        obj={"page":{"totalPages":(len(rows)+size-1)//size,"totalElements":len(rows),"number":page},
             "_embedded":{resource:rows[page*size:page*size+size]}}
        return obj,2048


def packet():
    return c.encode(c.collect(Feed(),TODAY))


class CalendarTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.data=packet()

    def test_market_events(self):
        self.assertEqual(c.parse_time("12/23/2025 22:45:00.000Z",date(2025,12,24))[0],"2025-12-23T22:45:00Z")
        self.assertEqual(c.dates("12-24-25"),{date(2025,12,24)})
        decoded=c.decode(self.data)
        self.assertEqual(len(decoded["groups"]),6)
        schedules={k:g["days"] for g in decoded["groups"] for k in g["products"]}
        self.assertEqual(len(schedules),24)
        self.assertIs(schedules["CME:ES"],schedules["CME:MES"])
        es=dict((r[0],r[1:]) for r in schedules["CME:ES"])
        self.assertNotIn(20261126,es)
        self.assertEqual(len(es[20261127]),4)
        for code in ("COMEX:GC","NYMEX:CL","CME:6E","CBOT:ZN","CME:NQ","CBOT:ZC"):
            row=next(d for d in schedules[code] if d[0]==20261127)
            zone=c.ZoneInfo("Asia/Shanghai")
            end=datetime.fromtimestamp((row[-1]-1000)/1000,zone)
            last="02:04:59" if code=="CBOT:ZC" else ("02:14:59" if code in ("CBOT:ZN","CME:NQ") else "03:44:59")
            self.assertEqual(end.strftime("%F %T"),"2026-11-28 "+last)
            if code=="CBOT:ZC":
                self.assertEqual(len(row),3)
                self.assertEqual(datetime.fromtimestamp(row[1]/1000,zone).strftime("%F %T"),"2026-11-27 22:30:00")
            else:
                self.assertEqual(len(row),5)
                self.assertEqual(datetime.fromtimestamp(row[1]/1000,zone).strftime("%F %T"),"2026-11-26 07:00:00")
                stop="06:00:00" if code=="CME:6E" else ("02:00:00" if last=="02:14:59" else "03:30:00")
                self.assertEqual(datetime.fromtimestamp(row[2]/1000,zone).strftime("%F %T"),"2026-11-27 "+stop)
                self.assertEqual(datetime.fromtimestamp(row[-2]/1000,zone).strftime("%F %T"),"2026-11-27 07:00:00")
        self.assertEqual(datetime.fromtimestamp(es[20261127][0]/1000,timezone.utc),
                         datetime(2026,11,25,23,tzinfo=timezone.utc))
        self.assertEqual(datetime.fromtimestamp(es[20260603][0]/1000,timezone.utc).hour,22)
        self.assertTrue(c.near_exception(decoded,date(2026,12,22)))
        self.assertFalse(c.near_exception(decoded,date(2026,12,1)))
        self.assertEqual(c.encode(c.collect(Feed(4),TODAY,decoded)),self.data)

    def test_reject_incomplete_or_ambiguous(self):
        bad=Feed()
        bad.rows.append(dict(bad.rows[1],tradingScheduleId=-1))
        with self.assertRaises(c.CheckError):
            c.collect(bad,TODAY)
        bad=Feed()
        bad.products.pop(1)
        with self.assertRaises(c.CheckError):
            c.collect(bad,TODAY)
        missing=Feed()
        missing.rows[1]["marketEventsByDate"][3]["marketEvents"]=missing.rows[1]["marketEventsByDate"][3]["marketEvents"][2:]
        with self.assertRaises(c.CheckError):
            c.collect(missing,TODAY)

    def test_version_and_failure(self):
        with tempfile.TemporaryDirectory() as td:
            root=Path(td)
            c.publish(root,Feed,NOW,True)
            path=root/"active.bin"
            self.assertEqual(path.read_bytes(),self.data)
            previous=path.stat().st_ino
            c.publish(root,Feed,NOW+10,True)
            self.assertEqual(path.stat().st_ino,previous)
            c.publish(root,lambda:self.fail("unnecessary fetch"),NOW+20,False)
            class Partial(Feed):
                def read(self,resource,page,size):
                    obj,n=super().read(resource,page,size)
                    if page:
                        obj["page"]["totalElements"]+=1
                    return obj,n
            with self.assertRaises(c.CheckError):
                c.publish(root,Partial,NOW+20,True)
            self.assertEqual(path.read_bytes(),self.data)
            feed=Feed()
            feed.rows[1]["marketEventsByDate"][20]["marketEvents"][1]["marketEventTime"]=event(
                next(iter(c.dates(feed.rows[1]["marketEventsByDate"][20]["tradingDate"]))),14,0,"pcp")["marketEventTime"]
            c.publish(root,lambda:feed,NOW+30,True)
            self.assertEqual((root/"previous.bin").read_bytes(),self.data)
            self.assertNotEqual(path.read_bytes(),self.data)
            path.write_bytes(b"truncated")
            with self.assertRaises(c.CheckError):
                c.publish(root,Partial,NOW+40,True)
            self.assertEqual(path.read_bytes(),self.data)

    def test_flask(self):
        import sys
        sys.path.insert(0,str(HERE.parent))
        import service
        client=service.app.test_client()
        url="/ut/v1/cme-calendar"
        content=(HERE.parent/"service.py").read_text()
        block=build.route(content)
        original=content.encode().replace(block,b"")
        self.assertEqual(install.inject(original,block),content.encode())
        self.assertEqual(install.inject(content.encode(),block),content.encode())
        with tempfile.TemporaryDirectory() as td, patch.object(service,"connect",side_effect=AssertionError("DB accessed")):
            path=Path(td)/"active.bin"
            with patch.object(service,"open",lambda name,mode: path.open(mode),create=True):
                self.assertEqual(client.post(url).status_code,503)
                path.write_bytes(self.data)
                self.assertEqual(client.post(url).data,self.data)
                self.assertEqual(client.post(url,data=self.data[:64]).data,b"SAME")
                self.assertEqual(client.post(url,data=b"0"*64).data,self.data)
                self.assertEqual(client.post(url,data=b"x"*64).status_code,400)
                self.assertEqual(client.post(url,data=b"1"*65).status_code,400)
                self.assertEqual(client.get(url).status_code,405)
                path.write_bytes(b"broken")
                self.assertEqual(client.post(url).status_code,503)


if __name__=="__main__":
    unittest.main()
