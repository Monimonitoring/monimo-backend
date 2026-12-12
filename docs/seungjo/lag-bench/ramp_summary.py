"""ramp.sh 결과를 단계마다 한 줄로 접는다 : 넣은 양 · 랙(p50 · p95 · 최대 · 기울기) · 비우는 시간 · CPU · insert 시간"""
import csv
import os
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
cpu = defaultdict(list)
for r in csv.DictReader(open(f"{d}/cpu.tsv"), delimiter="\t"):
    v = num(r["cpu_pct"])
    if v is not None:
        cpu[(r["instances"], r["container"])].append(v)
drain = {r["instances"]: r["seconds"] for r in csv.DictReader(open(f"{d}/steps.tsv"), delimiter="\t") if r["phase"] == "drain"}
ins = {}
try:
    for row in csv.reader(open(f"{d}/inserts.tsv"), delimiter="\t"):
        if row[1] == table:
            ins[row[0]] = (row[2], row[4])  # 횟수 · p95 ms
except FileNotFoundError:
    pass

steps = sorted({k[0] for k in lag}, key=int)
print(f"신호 {signal} (토픽 {topic})")
print("인스턴스\t넣은양/초(목표)\t랙초 p50/p95/최대\t랙레코드 최대\t기울기(건/초)\t다른토픽 랙초 최대\t비우기초\tinsert 횟수·p95ms\tCPU% loadgen/collector/ingester/clickhouse\t판정")
for n in steps:
    rows = lag[(n, topic)]
    ages = [a for _, _, a in rows if a is not None]
    recs = [r for _, r, _ in rows if r is not None]
    sl = slope([(t, r) for t, r, _ in rows if r is not None and t >= 30])
    others = max((a for k, v in lag.items() if k[0] == n and k[1] != topic for _, _, a in v if a is not None), default=0)
    sent = [num(r["items_per_s"]) for r in csv.DictReader(open(f"{d}/loadgen-{n}.tsv"), delimiter="\t") if r["signal"] == signal]
    sent = [x for x in sent if x]
    target = {"traces": int(n) * 10 * 13.3, "logs": int(n) * 10 * 0.67}.get(signal)
    if os.environ.get("LOADER") == "replay":  # replay 는 항목이 아니라 raw 레코드를 센다 (#310)
        target = int(n) * float(os.environ["PER_INSTANCE"])
    sent_s = f"{st.mean(sent[1:-1] or sent):,.0f}" if sent else "-"
    sent_s += f"({target:,.0f})" if target else ""
    c = "/".join(f"{st.mean(cpu[(n, k)]):.0f}" if cpu[(n, k)] else "-" for k in
                 ("monimo-lag-loadgen", "monimo-dev-collector-1", "monimo-dev-ingester-1", "monimo-dev-clickhouse-1"))
    p95 = pct(ages, 0.95)
    ok = p95 is not None and p95 <= 5 and (sl or 0) <= 0.05
    print(f"{n}\t{sent_s}\t{pct(ages, .5)}/{p95}/{max(ages) if ages else None}\t{max(recs) if recs else None}\t"
          f"{"-" if sl is None else f"{sl:.2f}"}\t{others}\t{drain.get(n)}\t{'·'.join(ins.get(n, ('-', '-')))}\t{c}\t{'버팀' if ok else '못 버팀'}")
print("판정 = 랙 시간 p95 5초 이하 · 기울기 0.05건/초 이하 (plan.md 0단계 L)")
