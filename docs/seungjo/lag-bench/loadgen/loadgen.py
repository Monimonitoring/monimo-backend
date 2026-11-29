"""감시 대상 앱 인스턴스 N개인 척 OTLP 를 Collector 로 보낸다 (컨슈머 랙 고도화 1단계 뒷부분, plan.md).

- 원본 : capture.py 가 떠 둔 쇼핑몰 실데이터 (/templates/<신호>/<서비스>-<번호>.bin)
- 이름 : 서비스 = shop-gateway · shop-order · shop-inventory · shop-payment + svc-005 ~ svc-050, 서비스마다 인스턴스 -01 ~ -10
  - 가짜 서비스는 쇼핑몰 넷의 레코드 모양을 돌아가며 빌려 쓴다 (svc-005 = gateway 모양, svc-006 = order 모양 ...)
- 간격 : 실제 에이전트처럼 인스턴스마다 트레이스 5초 · 로그 1초 · 메트릭 60초에 한 번. 시작 시각은 인스턴스마다 흩는다
- 양 (단위값은 1단계 실측, Notion 「컨슈머 랙 고도화 : 목표와 1단계」)
  - 인스턴스 하나의 초당 요청 = --req-per-instance (중간 회사 : 5,000 ÷ 500 = 10)
  - 트레이스 : 요청당 스팬 --spans-per-req (13.3). 샘플링 **전** 양을 보낸다. Collector 가 서비스별 비율(1%)로 거른다
  - 로그 : 요청당 줄 --log-lines-per-req (0.67)
  - 메트릭 : 원본 요청 하나를 60초마다 그대로 (인스턴스당 줄 수 = 쇼핑몰 실측)
- 바꾸는 칸 : service.name · service.instance.id · trace_id · span_id(보낼 때마다 새로, 같은 내용이면 insert 중복 제거에 걸린다) · 시각(보내는 순간으로)
- 기록 : 10초마다 신호별 요청/초 · 항목/초 · 바이트/초 · 실패 수 (stdout + --stats 파일)

사용 : python loadgen.py --instances 500 --duration 600 --signals traces,metrics,logs --stats /out/loadgen.tsv
"""
import argparse
import glob
import heapq
import math
import multiprocessing as mp
import os
import random
import time
from collections import defaultdict

import grpc
from opentelemetry.proto.collector.logs.v1 import logs_service_pb2, logs_service_pb2_grpc
from opentelemetry.proto.collector.metrics.v1 import metrics_service_pb2, metrics_service_pb2_grpc
from opentelemetry.proto.collector.trace.v1 import trace_service_pb2, trace_service_pb2_grpc
from opentelemetry.proto.logs.v1.logs_pb2 import ResourceLogs, ScopeLogs
from opentelemetry.proto.resource.v1.resource_pb2 import Resource
from opentelemetry.proto.trace.v1.trace_pb2 import ResourceSpans, ScopeSpans, Span

SHOP = ("shop-gateway", "shop-order", "shop-inventory", "shop-payment")
TRACE_EVERY = 5.0
LOG_EVERY = 1.0  # 에이전트 2.31.1 BatchLogRecordProcessor 기본 1,000ms. 쇼핑몰 inventory 로 1.00초 확인 (2026-11-30)
METRIC_EVERY = 60.0


# ---------- 원본 읽기 ----------

def load_templates(root):
    """서비스마다 트레이스 조각 · 메트릭 요청 · 로그 줄 묶음"""
    frags, metrics, logs, resources = defaultdict(list), defaultdict(list), defaultdict(list), {}
    for path in sorted(glob.glob(f"{root}/traces/*.bin")):
        svc = os.path.basename(path).rsplit("-", 1)[0]
        req = trace_service_pb2.ExportTraceServiceRequest.FromString(open(path, "rb").read())
        for rs in req.resource_spans:
            resources.setdefault(svc, rs.resource)
            # 트레이스 조각 = 이 에이전트가 가진 한 trace 의 스팬들 (다른 서비스 몫은 그 서비스 에이전트가 보낸다)
            by_trace = defaultdict(list)
            for ss in rs.scope_spans:
                for sp in ss.spans:
                    by_trace[sp.trace_id].append((ss.scope, sp))
            frags[svc].extend(by_trace.values())
    for path in sorted(glob.glob(f"{root}/metrics/*.bin")):
        svc = os.path.basename(path).rsplit("-", 1)[0]
        metrics[svc].append(metrics_service_pb2.ExportMetricsServiceRequest.FromString(open(path, "rb").read()))
    for path in sorted(glob.glob(f"{root}/logs/*.bin")):
        svc = os.path.basename(path).rsplit("-", 1)[0]
        req = logs_service_pb2.ExportLogsServiceRequest.FromString(open(path, "rb").read())
        for rl in req.resource_logs:
            resources.setdefault(svc, rl.resource)
            for sl in rl.scope_logs:
                logs[svc].extend((sl.scope, lr) for lr in sl.log_records)
    any_logs = [x for v in logs.values() for x in v]
    for s in SHOP:  # 로그를 거의 안 남기는 서비스(gateway 등)도 줄 모양은 빌려 온다
        if not logs[s]:
            logs[s] = any_logs
    missing = [s for s in SHOP if not frags[s] or not metrics[s]]
    if missing:
        raise SystemExit(f"원본이 모자라다 : {missing}. capture.py 를 쇼핑몰에 부하를 넣는 동안 다시 돌린다")
    return frags, metrics, logs, resources


# ---------- 가짜 인스턴스 ----------

def instances(n, per_service):
    out = []
    for i in range(math.ceil(n / per_service)):
        name = SHOP[i] if i < len(SHOP) else f"svc-{i + 1:03d}"
        shape = SHOP[i % len(SHOP)]
        for k in range(1, per_service + 1):
            out.append((name, f"{name}-{k:02d}", shape))
    return out[:n]


def resource_for(template, service, instance):
    r = Resource()
    r.CopyFrom(template)
    seen = set()
    for kv in r.attributes:
        if kv.key == "service.name":
            kv.value.string_value = service
        elif kv.key in ("service.instance.id", "host.name", "k8s.pod.name"):
            kv.value.string_value = instance
        seen.add(kv.key)
    if "service.instance.id" not in seen:
        kv = r.attributes.add()
        kv.key, kv.value.string_value = "service.instance.id", instance
    return r


def shift_points(m, delta):
    """메트릭 한 개의 데이터 포인트 시각을 delta 만큼 옮긴다 (종류마다 칸이 다르다)"""
    for kind in ("gauge", "sum", "histogram", "exponential_histogram", "summary"):
        if m.HasField(kind):
            for dp in getattr(m, kind).data_points:
                if dp.start_time_unix_nano:
                    dp.start_time_unix_nano += delta
                if dp.time_unix_nano:
                    dp.time_unix_nano += delta


# ---------- 한 번 보낼 요청 만들기 ----------

def build_traces(frag_pool, resource, span_quota, rnd):
    rs = ResourceSpans()
    rs.resource.CopyFrom(resource)
    now = time.time_ns()
    spans = 0
    while spans < span_quota:
        frag = rnd.choice(frag_pool)
        trace_id = rnd.randbytes(16)  # 새 trace 라 Collector 1% 샘플링이 운영처럼 고르게 걸린다
        ids = {sp.span_id: rnd.randbytes(8) for _, sp in frag}
        delta = now - min(sp.start_time_unix_nano for _, sp in frag)
        ss = rs.scope_spans.add()
        ss.scope.CopyFrom(frag[0][0])
        for _, src in frag:
            sp = ss.spans.add()
            sp.CopyFrom(src)
            sp.trace_id = trace_id
            sp.span_id = ids[src.span_id]
            sp.parent_span_id = ids.get(src.parent_span_id, rnd.randbytes(8)) if src.parent_span_id else b""
            sp.start_time_unix_nano += delta
            sp.end_time_unix_nano += delta
            for ev in sp.events:
                ev.time_unix_nano += delta
            sp.ClearField("links")
        spans += len(frag)
    req = trace_service_pb2.ExportTraceServiceRequest()
    req.resource_spans.append(rs)
    return req, spans


def build_logs(log_pool, resource, lines, rnd):
    rl = ResourceLogs()
    rl.resource.CopyFrom(resource)
    sl = rl.scope_logs.add()
    now = time.time_ns()
    for _ in range(lines):
        scope, src = rnd.choice(log_pool)
        if not sl.HasField("scope"):
            sl.scope.CopyFrom(scope)
        lr = sl.log_records.add()
        lr.CopyFrom(src)
        lr.time_unix_nano = now
        lr.observed_time_unix_nano = now
        lr.trace_id = b""
        lr.span_id = b""
    req = logs_service_pb2.ExportLogsServiceRequest()
    req.resource_logs.append(rl)
    return req, lines


def build_metrics(template_req, resource):
    req = metrics_service_pb2.ExportMetricsServiceRequest()
    req.CopyFrom(template_req)
    now = time.time_ns()
    rows = 0
    for rm in req.resource_metrics:
        rm.resource.CopyFrom(resource)
        times = [dp.time_unix_nano for sm in rm.scope_metrics for m in sm.metrics
                 for kind in ("gauge", "sum", "histogram", "exponential_histogram", "summary") if m.HasField(kind)
                 for dp in getattr(m, kind).data_points if dp.time_unix_nano]
        delta = now - max(times) if times else 0
        for sm in rm.scope_metrics:
            for m in sm.metrics:
                shift_points(m, delta)
                rows += 1
    return req, rows


# ---------- 일꾼 ----------

def worker(wid, my_instances, a, queue):
    # 무슨 일이 있어도 끝 신호(None)를 보낸다 : 안 보내면 main 이 영원히 기다린다 (실측 : 인스턴스 1,000 에서 Collector 가
    # 30초 기한을 넘겨 예외가 났고, 일꾼이 죽어 컨테이너가 끝나지 않았다)
    try:
        _worker(wid, my_instances, a, queue)
    except Exception as e:
        print(f"일꾼 {wid} 멈춤 : {e!r}", flush=True)
    finally:
        queue.put((wid, None))


def _worker(wid, my_instances, a, queue):
    rnd = random.Random(wid * 7919 + int(time.time()))
    frags, metrics, logs, resources = load_templates(a.templates)
    channel = grpc.insecure_channel(a.collector)
    stubs = {
        "traces": trace_service_pb2_grpc.TraceServiceStub(channel).Export,
        "metrics": metrics_service_pb2_grpc.MetricsServiceStub(channel).Export,
        "logs": logs_service_pb2_grpc.LogsServiceStub(channel).Export,
    }
    signals = set(a.signals.split(","))
    every = {"traces": TRACE_EVERY, "metrics": METRIC_EVERY, "logs": LOG_EVERY}
    span_quota = a.req_per_instance * TRACE_EVERY * a.spans_per_req
    log_lines = a.req_per_instance * LOG_EVERY * a.log_lines_per_req
    carry = defaultdict(float)  # 로그 줄 소수점 이월

    start = time.time()
    heap = []
    for idx, (svc, inst, shape) in enumerate(my_instances):
        res = resource_for(resources[shape], svc, inst)
        for s in signals:
            heapq.heappush(heap, (start + rnd.uniform(0, every[s]), s, idx, res, shape))

    stats = defaultdict(lambda: [0, 0, 0, 0])  # 신호 → [요청, 항목, 바이트, 실패]
    inflight = []
    last_flush = time.time()
    end = start + a.duration

    def done(fut, signal):
        if fut.exception() is not None:
            stats[signal][3] += 1

    while heap and heap[0][0] < end:
        due, signal, idx, res, shape = heapq.heappop(heap)
        wait = due - time.time()
        if wait > 0:
            time.sleep(wait)
        if signal == "traces":
            req, items = build_traces(frags[shape], res, span_quota, rnd)
        elif signal == "logs":
            carry[idx] += log_lines
            n = int(carry[idx])
            carry[idx] -= n
            req, items = (build_logs(logs[shape], res, n, rnd) if n else (None, 0))
        else:
            req, items = build_metrics(rnd.choice(metrics[shape]), res)
        if req is not None:
            payload = req.ByteSize()
            fut = stubs[signal].future(req, timeout=30)
            fut.add_done_callback(lambda f, s=signal: done(f, s))
            inflight.append(fut)
            st = stats[signal]
            st[0] += 1
            st[1] += items
            st[2] += payload
        heapq.heappush(heap, (due + every[signal], signal, idx, res, shape))
        # 보내는 쪽이 밀리면 기다린다 : 실패 대신 「목표만큼 못 넣었다」로 기록에 드러나게
        if len(inflight) > a.max_inflight:
            inflight = [f for f in inflight if not f.done()]
            while len(inflight) > a.max_inflight:
                try:
                    inflight[0].result()
                except Exception:
                    pass  # 실패는 done() 콜백이 이미 셌다. 여기서 터지면 일꾼이 죽고 main 이 영원히 기다린다
                inflight = [f for f in inflight if not f.done()]
        if time.time() - last_flush >= 1:
            queue.put((wid, dict(stats)))
            stats.clear()
            last_flush = time.time()
    for f in inflight:
        try:
            f.result()
        except Exception:
            pass
    queue.put((wid, dict(stats)))


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--collector", default="collector:4317")
    p.add_argument("--templates", default="/templates")
    p.add_argument("--instances", type=int, default=500)
    p.add_argument("--per-service", type=int, default=10)
    p.add_argument("--req-per-instance", type=float, default=10.0)
    p.add_argument("--spans-per-req", type=float, default=13.3)
    p.add_argument("--log-lines-per-req", type=float, default=0.67)
    p.add_argument("--signals", default="traces,metrics,logs")
    p.add_argument("--duration", type=float, default=600)
    p.add_argument("--workers", type=int, default=max(1, os.cpu_count() // 2))
    p.add_argument("--max-inflight", type=int, default=64)
    p.add_argument("--stats", default="")
    a = p.parse_args()

    insts = instances(a.instances, a.per_service)
    services = sorted({s for s, _, _ in insts})
    print(f"인스턴스 {len(insts)} · 서비스 {len(services)} ({services[0]} ~ {services[-1]}) · 일꾼 {a.workers} · {a.signals} · {a.duration:.0f}초")
    print(f"목표 (샘플링 전) : 트레이스 {len(insts) * a.req_per_instance * a.spans_per_req:,.0f} 스팬/초 · "
          f"로그 {len(insts) * a.req_per_instance * a.log_lines_per_req:,.0f} 줄/초 · 메트릭 요청 {len(insts) / METRIC_EVERY:.1f}/초")

    queue = mp.Queue()
    procs = [mp.Process(target=worker, args=(w, insts[w::a.workers], a, queue)) for w in range(a.workers)]
    for pr in procs:
        pr.start()

    out = open(a.stats, "a") if a.stats else None
    if out and out.tell() == 0:
        out.write("t\tsignal\treq_per_s\titems_per_s\tbytes_per_s\terrors\n")
    t0 = time.time()
    window = defaultdict(lambda: [0, 0, 0, 0])
    last = t0
    alive = len(procs)
    while alive:
        wid, stats = queue.get()
        if stats is None:
            alive -= 1
        else:
            for s, v in stats.items():
                w = window[s]
                for i in range(4):
                    w[i] += v[i]
        now = time.time()
        if now - last >= 10 or not alive:
            span = max(now - last, 1e-9)
            for s in sorted(window):
                r, it, b, e = window[s]
                line = f"{now - t0:.0f}\t{s}\t{r / span:.1f}\t{it / span:.1f}\t{b / span:.0f}\t{e}"
                print(line)
                if out:
                    out.write(line + "\n")
                    out.flush()
            window.clear()
            last = now
    for pr in procs:
        pr.join()


if __name__ == "__main__":
    main()
