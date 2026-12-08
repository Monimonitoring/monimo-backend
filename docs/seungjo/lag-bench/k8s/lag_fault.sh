#!/usr/bin/env bash
# 장애 주입의 쿠버네티스 판 : 일정한 부하를 넣는 동안 ClickHouse 를 끄고, 랙이 몇 초 만에 생기고 자기 점검이 언제 잡고
# 되살린 뒤 몇 초 만에 따라잡는지 잰다 (compose 판 ../lag_fault.sh)
#
#   ./docs/seungjo/lag-bench/k8s/lag_fault.sh
#
# 장애 : ClickHouse StatefulSet 을 replicas 0 으로 내린다 (꺼짐). 되살림은 replicas 1 · Ready 까지 기다림
#   compose 판은 docker pause(멈춤)였다. 멈춤은 연결이 살아 있어 insert 가 대기 상한(30초)까지 붙잡혀 있고,
#   꺼짐은 연결이 바로 거절된다. 둘 다 일시 장애로 분류돼 재시도하는 것은 같다 (ADR #51 · #76)
#   볼륨(PVC)은 replicas 0 에서도 남는다 : 되살리면 같은 데이터로 뜬다
# 부하는 metrics 로 넣는다 : 트레이스는 Collector 가 샘플링해서(ADR #47) 넣은 만큼 Kafka 에 안 간다. compose 판과 같은 telemetrygen
# 결과 : $OUT/lag-<시각>.tsv (1초마다 한 줄) · $OUT/summary.tsv (한 번에 한 줄)
HERE=$(cd "$(dirname "$0")" && pwd)
. "$HERE/lib.sh"
RATE=${RATE:-20}            # telemetrygen 이 초당 보내는 지표 수
BEFORE=${BEFORE:-30}        # 장애 전 평소 구간 (초)
FAULT=${FAULT:-180}         # 장애 길이 (초). 판정 기준(기본 60초)보다 길어야 알아채는 시점을 볼 수 있다
AFTER=${AFTER:-120}         # 되살린 뒤 지켜보는 구간 (초)
OUT=${OUT:-$HOME/monimo-lag-bench/k8s-fault}
TOPIC=raw.metrics
TELEMETRYGEN=ghcr.io/open-telemetry/opentelemetry-collector-contrib/telemetrygen:v0.161.0
LOAD=monimo-lag-bench-load

# 되살리기는 무슨 일이 있어도 한다 : 꺼진 ClickHouse 를 남기면 다음 사람이 헤맨다
recover() { kubectl -n $DATA scale statefulset clickhouse --replicas=1 > /dev/null 2>&1 || true; }
cleanup() { recover; pf_stop; kubectl -n $APM delete pod $LOAD --ignore-not-found --wait=false > /dev/null 2>&1 || true; }
trap cleanup EXIT

kubectl -n $DATA rollout status statefulset/clickhouse --timeout=10s > /dev/null 2>&1 || fail "ClickHouse 가 Ready 가 아니다"
pf_up

# 시작 전에 밀린 것이 없을 때까지 기다린다 : 밀린 것을 비우는 중이면 평소 구간이 오염된다 (compose 판 실측)
for _ in $(seq 1 60); do
  [ "$(gauge monimo.ingester.consumer.lag.age "topic:$TOPIC")" = "0.0" ] && break
  sleep 1
done
[ "$(gauge monimo.ingester.consumer.lag.age "topic:$TOPIC")" = "0.0" ] || fail "60초를 기다려도 $TOPIC 랙이 0 이 아니다. 평소 상태가 아니라 시작하지 않는다"

mkdir -p "$OUT"
RUN=$(date +%m%d%H%M%S)
TSV="$OUT/lag-$RUN.tsv"
printf 't\tphase\tlag_records\tlag_age_sec\trefresh_age_sec\tcheck_ok\tcheck_error\tcheck_age_sec\tcheck_max_sec\n' > "$TSV"

TOTAL=$((BEFORE + FAULT + AFTER))
kubectl -n $APM delete pod $LOAD --ignore-not-found --wait=true > /dev/null 2>&1
kubectl -n $APM run $LOAD --image=$TELEMETRYGEN --restart=Never -l app.kubernetes.io/part-of=monimo-lag-bench -- \
  metrics --otlp-endpoint collector.$APM.svc.cluster.local:4317 --otlp-insecure --rate "$RATE" --duration "$((TOTAL + 10))s" > /dev/null \
  || fail "부하(telemetrygen)를 못 띄웠다"
kubectl -n $APM wait --for=condition=Ready pod/$LOAD --timeout=120s > /dev/null || fail "부하 파드가 안 떴다"
echo "== stop-clickhouse · 초당 $RATE 지표 · 평소 ${BEFORE}초 → 장애 ${FAULT}초 → 회복 ${AFTER}초 · 기록 $TSV"

start=$(date +%s)
phase=before
last=-1
fault_at=$BEFORE; recover_at=$((BEFORE + FAULT))   # 실제로 건 시각으로 아래에서 덮는다
# 시계로 박자를 잡는다 : 한 회차가 1초를 넘으면 그 사이 초는 건너뛰고 기록의 t 는 실제 흐른 초다
while :; do
  t=$(($(date +%s) - start))
  [ "$t" -gt "$TOTAL" ] && break
  if [ "$t" -eq "$last" ]; then sleep 0.1; continue; fi
  last=$t
  if [ "$phase" = before ] && [ "$t" -ge "$BEFORE" ]; then
    phase=fault
    fault_at=$(($(date +%s) - start))   # 명령을 내리기 전에 찍는다
    kubectl -n $DATA scale statefulset clickhouse --replicas=0 > /dev/null
    echo "-- ${fault_at}초 : 장애 시작 (ClickHouse replicas 0)"
  fi
  if [ "$phase" = fault ] && [ "$t" -ge $((BEFORE + FAULT)) ]; then
    phase=after
    recover_at=$(($(date +%s) - start))   # 되살리는 명령을 내린 시각
    recover
    echo "-- ${recover_at}초 : 되살림 (ClickHouse replicas 1)"
  fi
  printf '%s\t%s\t%s\t%s\t%s\t%s\n' "$t" "$phase" \
    "$(gauge monimo.ingester.consumer.lag.records "topic:$TOPIC")" \
    "$(gauge monimo.ingester.consumer.lag.age "topic:$TOPIC")" \
    "$(gauge monimo.ingester.consumer.lag.refresh.age)" \
    "$(selfcheck)" >> "$TSV"
done
kubectl -n $DATA rollout status statefulset/clickhouse --timeout=120s > /dev/null 2>&1 || echo "! ClickHouse 가 120초 안에 Ready 가 안 됐다"

# 요약 : 랙이 생긴 시점 · 장애 끝 무렵 크기 · 따라잡는 시간 · 자기 점검이 잡은 시점
python3 - "$TSV" "$RATE" "$fault_at" "$recover_at" "$FAULT" "$OUT/summary.tsv" "$RUN" <<'PY'
import csv, os, sys
tsv, rate, fault_at, recover_at, fault, summary, run = sys.argv[1:]
fault_at, recover_at, fault = int(fault_at), int(recover_at), int(fault)
rows = list(csv.DictReader(open(tsv), delimiter="\t"))
num = lambda v: float(v) if v not in ("", None) else None
phase = lambda p: [r for r in rows if r["phase"] == p]
baseline = max((num(r["lag_age_sec"]) or 0 for r in phase("before")), default=0)
onset = next((int(r["t"]) - fault_at for r in phase("fault") if (num(r["lag_age_sec"]) or 0) > baseline + 1), None)
last_fault = next((r for r in reversed(phase("fault")) if num(r["lag_records"]) is not None), None)
end_records = num(last_fault["lag_records"]) if last_fault else None
end_age = num(last_fault["lag_age_sec"]) if last_fault else None
detect = next((int(r["t"]) - fault_at for r in phase("fault") if r["check_ok"] == "False"), None)
caught_up = next((int(r["t"]) - recover_at for r in phase("after") if num(r["lag_age_sec"]) is not None and num(r["lag_age_sec"]) <= baseline + 1), None)
before_ok = all(r["check_ok"] == "True" for r in phase("before"))
max_records = max((num(r["lag_records"]) or 0 for r in rows), default=0)
max_age = max((num(r["lag_age_sec"]) or 0 for r in rows), default=0)
errors = sorted({r["check_error"] for r in phase("fault") if r["check_error"]})
show = lambda v: "없음" if v is None else f"{v}초"
print(f"평소 : 밀린 시간 최대 {baseline:.1f}초 · 자기 점검 전부 ok {'yes' if before_ok else 'NO (기준선이 깨졌다. 결과로 쓰지 않는다)'}")
print(f"랙이 생김 : 장애 시작 뒤 {show(onset)}")
print(f"자기 점검 ok=false : 장애 시작 뒤 {show(detect)} (error={','.join(errors) or '-'})")
print(f"장애 끝 무렵 : 레코드 {end_records} · {end_age}초 밀림 (장애 {fault}초)")
print(f"따라잡음 : 되살린 뒤 {show(caught_up)} (ClickHouse 가 다시 뜨는 시간 포함)")
print(f"가장 컸던 랙 : 레코드 {max_records:.0f} · {max_age:.1f}초")
new_file = not os.path.exists(summary)
with open(summary, "a") as f:
    if new_file:
        f.write("run\tmode\trate\tfault_sec\tbaseline_age_sec\tbefore_all_ok\tonset_sec\tend_records\tend_age_sec\tcaught_up_sec\tmax_lag_records\tmax_lag_age_sec\tcheck_false_sec\tcheck_errors\n")
    o = lambda v: "" if v is None else v
    f.write(f"{run}\tstop-clickhouse\t{rate}\t{fault}\t{baseline:.1f}\t{before_ok}\t{o(onset)}\t{o(end_records)}\t{o(end_age)}\t{o(caught_up)}\t{max_records:.0f}\t{max_age:.1f}\t{o(detect)}\t{','.join(errors)}\n")
PY
