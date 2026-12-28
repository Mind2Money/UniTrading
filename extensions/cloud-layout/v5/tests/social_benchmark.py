"""Synthetic requests on Linux. Run directly, using a trusted v2.0.0 service.py for comparison."""
import argparse
import importlib.util
import json
import multiprocessing
from concurrent.futures import ProcessPoolExecutor, ThreadPoolExecutor
from statistics import median
from time import perf_counter
import social_load

service = None
phase = None


def request(i):
    start=perf_counter()
    payload=dict(op='read',page='home' if i%2 else 'rank',phase=phase,limit=20 if phase else 30)
    headers={'Authorization':'Bearer mock%04d'%(i%1000),'X-UT-IP':'192.0.2.'+str(1+i%190)}
    with service.app.test_client() as client:
        response=client.post('/ut/v1/pine-social',json=payload,headers=headers)
        assert response.status_code==200,response.status_code
        assert len(json.loads(response.data)['posts'])==payload['limit']
        return (perf_counter()-start)*1000


def benchmark(label,backend,version,threads):
    global service,phase
    service=social_load.s=backend
    phase=version
    fixture=social_load.SocialLoad('test_query_budget')
    fixture.setUp()
    try:
        pool=ThreadPoolExecutor(8) if threads else ProcessPoolExecutor(4,mp_context=multiprocessing.get_context('fork'))
        with pool:
            start=perf_counter()
            values=sorted(pool.map(request,range(160 if threads else 400)))
            duration=perf_counter()-start
        print(f"{label} {len(values)} OK  {len(values)/duration:.1f} requests/s  "
              f"p50 {median(values):.1f} ms  p95 {values[int(len(values)*.95)-1]:.1f} ms")
    finally:
        fixture.doCleanups()


if __name__=='__main__':
    parser=argparse.ArgumentParser()
    parser.add_argument('--baseline',help='path to the trusted v2.0.0 Python service')
    parser.add_argument('--threads',action='store_true',help='8 threads instead of 4 Linux processes')
    options=parser.parse_args()
    current=social_load.s
    if options.baseline:
        spec=importlib.util.spec_from_file_location('baseline',options.baseline)
        old=importlib.util.module_from_spec(spec)
        spec.loader.exec_module(old)
        benchmark('2.0.0',old,0,options.threads)
    benchmark('Legacy client',current,0,options.threads)
    benchmark('Phase 1',current,1,options.threads)
