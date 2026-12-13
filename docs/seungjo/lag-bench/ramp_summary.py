"""ramp.sh 결과를 단계마다 한 줄로 접는다 : 넣은 양 · 랙(p50 · p95 · 최대 · 기울기) · 비우는 시간 · CPU · insert 시간"""
import csv
import glob
import os
import re
import statistics as st
import sys
from collections import defaultdict

d, signal = sys.argv[1], sys.argv[2]
topic = f"raw.{signal}"
table = {"traces": "monimo.spans", "metrics": "monimo.metrics_raw", "logs": "monimo.logs"}[signal]
num = lambda v: float(v) if v not in ("", None) else None


def pct(xs, q):
    xs = sorted(xs)
    return xs[min(len(xs) - 1, int(round(q * (len(xs) - 1))))] if xs else None


def slope(pts):  # 최소제곱 기울기 (초당 레코드)
    if len(pts) < 2:
        return None
    mx, my = st.mean(p[0] for p in pts), st.mean(p[1] for p in pts)
    den = sum((x - mx) ** 2 for x, _ in pts)
    return sum((x - mx) * (y - my) for x, y in pts) / den if den else 0.0


lag = defaultdict(list)
for r in csv.DictReader(open(f"{d}/lag.tsv"), delimiter="\t"):
    lag[(r["instances"], r["topic"])].append((int(r["t"]), num(r["lag_records"]), num(r["lag_age_sec"])))
# 부하 컨테이너는 신호마다 하나라(#312) 이름이 monimo-lag-loadgen-<신호> 다. 같은 시각끼리 더해 하나로 본다
cpu = defaultdict(list)
loadgen_at = defaultdict(float)
mem = defaultdict(list)  # 컨테이너 메모리 MiB (#312)


def mib(v):  # "512.3MiB / 7.6GiB" 의 앞쪽
    m = re.match(r"([\d.]+)\s*([KMG]i?B|B)", (v or "").strip())
    if not m:
        return None
    return float(m.group(1)) * {"B": 1 / 2**20, "KiB": 1 / 1024, "KB": 1 / 1024, "MiB": 1, "MB": 1, "GiB": 1024, "GB": 1024}[m.group(2)]


for r in csv.DictReader(open(f"{d}/cpu.tsv"), delimiter="\t"):
    v = num(r["cpu_pct"])
    if v is None:
        continue
    if r["container"].startswith("monimo-lag-loadgen"):
        loadgen_at[(r["instances"], r["t"])] += v
    else:
        cpu[(r["instances"], r["container"])].append(v)
    m = mib(r.get("mem"))
    if m is not None:
        mem[(r["instances"], r["container"])].append(m)
for (n, _), v in loadgen_at.items():
    cpu[(n, "monimo-lag-loadgen")].append(v)
# Ingester 가 여러 대일 수 있다 (#312 C). ramp.sh 가 INGESTERS 로 이름을 넘긴다. 전 결과는 container 칸이 없어 첫 대로 본다
ingesters = os.environ.get("INGESTERS", "monimo-dev-ingester-1").split()
heap = defaultdict(list)
try:
    for r in csv.DictReader(open(f"{d}/jvm.tsv"), delimiter="\t"):
        if num(r["heap_bytes"]) is not None:
            heap[(r["instances"], r.get("container") or ingesters[0])].append(num(r["heap_bytes"]) / 2**20)
except FileNotFoundError:
    pass
steps_rows = list(csv.DictReader(open(f"{d}/steps.tsv"), delimiter="\t"))
drain = {r["instances"]: r["seconds"] for r in steps_rows if r["phase"] == "drain"}
gc = {r["instances"]: r["seconds"] for r in steps_rows if r["phase"] == "gc_sec"}
restarts = {r["instances"]: r["seconds"] for r in steps_rows if r["phase"] == "restarts"}
ins = {}
try:
    for row in csv.reader(open(f"{d}/inserts.tsv"), delimiter="\t"):
        if row[1] == table:
            # 횟수 · p95 ms · 행/insert · insert CPU 초 (뒤 둘은 #312 부터)
            ins[row[0]] = (row[2], row[4], *(row[6:8] if len(row) >= 8 else ("-", "-")))
except FileNotFoundError:
    pass
# 머지 : monimo 의 모든 표(원본 + MV 집계 표) 합. 집계 표도 insert 마다 파트가 생겨 머지한다
merges = defaultdict(lambda: [0, 0.0])
try:
    for row in csv.reader(open(f"{d}/merges.tsv"), delimiter="\t"):
        merges[row[0]][0] += int(row[2])
        merges[row[0]][1] += float(row[3])
except FileNotFoundError:
    pass

steps = sorted({k[0] for k in lag}, key=int)
print(f"신호 {signal} (토픽 {topic})")
print("인스턴스\t넣은양/초(목표)\t랙초 p50/p95/최대\t랙레코드 최대\t기울기(건/초)\t다른토픽 랙초 최대\t비우기초\tinsert 횟수·p95ms·행/insert·CPU초\t머지 횟수·초\tCPU% loadgen/kafka/ingester/clickhouse\tIngester 힙MiB 최대·GC초·컨테이너MiB 최대·재시작\t판정")
print("(Ingester 가 여러 대면 CPU · 힙 · 컨테이너 메모리를 대마다 + 로 잇는다. replay 는 Collector 를 거치지 않아 그 칸을 뺐다)")
for n in steps:
    rows = lag[(n, topic)]
    ages = [a for _, _, a in rows if a is not None]
    recs = [r for _, r, _ in rows if r is not None]
    sl = slope([(t, r) for t, r, _ in rows if r is not None and t >= 30])
    others = max((a for k, v in lag.items() if k[0] == n and k[1] != topic for _, _, a in v if a is not None), default=0)
    # loadgen-<n>.tsv (#312 전) 또는 loadgen-<n>-<신호>.tsv
    sent = [num(r["items_per_s"]) for f in glob.glob(f"{d}/loadgen-{n}.tsv") + glob.glob(f"{d}/loadgen-{n}-*.tsv")
            for r in csv.DictReader(open(f), delimiter="\t") if r["signal"] == signal]
    sent = [x for x in sent if x]
    target = {"traces": int(n) * 10 * 13.3, "logs": int(n) * 10 * 0.67}.get(signal)
    if os.environ.get("LOADER") == "replay":  # replay 는 항목이 아니라 raw 레코드를 센다 (#310)
        target = int(n) * float(os.environ["PER_INSTANCE"])
    sent_s = f"{st.mean(sent[1:-1] or sent):,.0f}" if sent else "-"
    sent_s += f"({target:,.0f})" if target else ""
    avg = lambda k: f"{st.mean(cpu[(n, k)]):.0f}" if cpu[(n, k)] else "-"
    c = "/".join([avg("monimo-lag-loadgen"), avg("monimo-dev-kafka-1"), "+".join(avg(k) for k in ingesters),
                  avg("monimo-dev-clickhouse-1")])
    p95 = pct(ages, 0.95)
    # 판정 (#312 에서 바꿨다) : 랙 p95 5초 이하 + 밀린 양이 넣는 양의 1% 넘는 속도로 늘지 않는다.
    # 전에는 기울기 0.05건/초 이하였는데, 초당 1만 건을 넣을 때 기울기 2건/초(넣는 양의 0.02%)에도 「못 버팀」이 떠 잡음을 판정했다
    rate = st.mean(sent[1:-1] or sent) if sent else (target or 0)
    ok = p95 is not None and p95 <= 5 and (sl or 0) <= max(0.05, 0.01 * rate)
    mx = lambda xs: f"{max(xs):.0f}" if xs else "-"
    jv = "·".join(["+".join(mx(heap[(n, k)]) for k in ingesters), gc.get(n, "-"),
                   "+".join(mx(mem[(n, k)]) for k in ingesters), restarts.get(n, "-")])
    print(f"{n}\t{sent_s}\t{pct(ages, .5)}/{p95}/{max(ages) if ages else None}\t{max(recs) if recs else None}\t"
          f"{"-" if sl is None else f"{sl:.2f}"}\t{others}\t{drain.get(n)}\t{'·'.join(ins.get(n, ('-',) * 4))}\t{'·'.join(map(str, (merges[n][0], round(merges[n][1], 1)))) if n in merges else '-'}\t{c}\t{jv}\t{'버팀' if ok else '못 버팀'}")
print("판정 = 랙 시간 p95 5초 이하 · 밀린 양 기울기가 넣는 양의 1% 이하 (#312, 전에는 0.05건/초)")
