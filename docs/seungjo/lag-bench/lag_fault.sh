#!/usr/bin/env bash
# 컨슈머 랙 장애 주입 (ADR #75) : 일정한 부하를 넣는 동안 장애를 하나 넣고, 랙이 몇 초 만에 생기고 얼마나 커지고 되살린 뒤 몇 초 만에 따라잡는지 잰다.
#
#   MODE=pause-clickhouse  ClickHouse 를 멈춘다 (docker pause). Ingester 는 insert 를 붙잡고 기다리고 랙이 쌓인다
#   MODE=stop-ingester     Ingester 를 끈다. 게이지를 못 읽어 바로 unreachable 이 나와야 한다
#
# 부하는 metrics 로 넣는다 : 트레이스는 Collector 가 샘플링해서(ADR #47) 넣은 만큼 Kafka 에 안 간다.
#
# 사용 (로컬 compose 가 떠 있어야 한다)
#   docker compose --profile collector --profile ingester --profile api-server up -d --wait --build
#   MODE=pause-clickhouse ./docs/seungjo/lag-bench/lag_fault.sh
#
# 결과 : $OUT/lag-<MODE>-<시각>.tsv (1초마다 한 줄) · $OUT/summary.tsv (한 번에 한 줄)
set -euo pipefail
cd "$(dirname "$0")/../../.."
[ -f .env ] && set -a && . ./.env && set +a

MODE=${MODE:-pause-clickhouse}
RATE=${RATE:-20}            # telemetrygen 이 초당 보내는 지표 수
BEFORE=${BEFORE:-30}        # 장애 전 평소 구간 (초)
FAULT=${FAULT:-180}         # 장애 길이 (초). 판정 기준(기본 60초)보다 길어야 알아채는 시점을 볼 수 있다
AFTER=${AFTER:-120}         # 되살린 뒤 지켜보는 구간 (초)
OUT=${OUT:-/tmp/monimo-lag-bench}
TOPIC=raw.metrics

API=localhost:${API_SERVER_HTTP_PORT:-8080}
INGESTER=localhost:${INGESTER_MANAGEMENT_PORT:-18082}
TOKEN=${MONIMO_INTERNAL_TOKEN:-local-internal-token}
TELEMETRYGEN=ghcr.io/open-telemetry/opentelemetry-collector-contrib/telemetrygen:v0.161.0
NET=monimo-dev
LOAD=monimo-lag-bench-load
COMPOSE="docker compose --profile collector --profile ingester --profile api-server"

fail() { echo "✗ $1" >&2; exit 1; }

case "$MODE" in pause-clickhouse | stop-ingester) ;; *) fail "MODE 는 pause-clickhouse · stop-ingester 중 하나 ($MODE)" ;; esac
[ "${COLLECTOR_TLS_CLIENT_AUTH:-none}" = none ] || fail "Collector 가 TLS 다 (COLLECTOR_TLS_CLIENT_AUTH=${COLLECTOR_TLS_CLIENT_AUTH}). 이 스크립트는 평문 부하만 넣는다"
for s in collector ingester api-server clickhouse; do
  h=$($COMPOSE ps --format '{{.Service}} {{.Health}}' | awk -v s="$s" '$1 == s { print $2 }')
  [ "$h" = healthy ] || fail "$s 상태 : ${h:-꺼져 있음} ($COMPOSE up -d --wait --build)"
done

# 되살리기는 무슨 일이 있어도 한다 : 멈춘 ClickHouse · 꺼진 Ingester 를 남기면 다음 사람이 헤맨다
recover() {
  case "$MODE" in
    pause-clickhouse) $COMPOSE unpause clickhouse > /dev/null 2>&1 || true ;;
    stop-ingester) $COMPOSE start ingester > /dev/null 2>&1 || true ;;
  esac
}
cleanup() { recover; docker rm -f "$LOAD" > /dev/null 2>&1 || true; }
trap cleanup EXIT

# 한 시점의 값. 못 읽으면 빈 칸(0 으로 치지 않는다 : 「못 읽음」 과 「0」 은 다르다)
gauge() {   # $1 = 게이지 이름, $2 = tag (없으면 빈 글자)
  local q=""; [ -n "${2:-}" ] && q="?tag=$2"
  curl -fs --max-time 2 "http://$INGESTER/actuator/metrics/$1$q" \
    | python3 -c 'import json,sys; print(json.load(sys.stdin)["measurements"][0]["value"])' 2> /dev/null || true
}
selfcheck() {   # ok · error · age_sec 를 탭으로. 못 부르면 빈 칸 셋
  curl -fs --max-time 9 -H "X-Internal-Token: $TOKEN" "http://$API/api/v1/internal/self-check" \
    | python3 -c 'import json,sys; i=json.load(sys.stdin)["data"]["ingester"]; print("\t".join(str(i.get(k) if i.get(k) is not None else "") for k in ("ok","error","age_sec")))' 2> /dev/null \
    || printf '\t\t\n'
}

# 시작 전에 밀린 것이 없을 때까지 기다린다 : 방금 다시 켠 Ingester 가 밀린 것을 비우는 중이면 평소 구간이 오염된다
# (실측 : 다시 빌드하자마자 돌린 회차의 평소 구간 첫 9초가 「4건 · 11초 밀림」이었다)
for _ in $(seq 1 60); do
  [ "$(gauge monimo.ingester.consumer.lag.age "topic:$TOPIC")" = "0.0" ] && break
  sleep 1
done
[ "$(gauge monimo.ingester.consumer.lag.age "topic:$TOPIC")" = "0.0" ] || fail "60초를 기다려도 $TOPIC 랙이 0 이 아니다. 평소 상태가 아니라 시작하지 않는다"

mkdir -p "$OUT"
RUN=$(date +%m%d%H%M%S)
TSV="$OUT/lag-$MODE-$RUN.tsv"
printf 't\tphase\tlag_records\tlag_age_sec\trefresh_age_sec\tcheck_ok\tcheck_error\tcheck_age_sec\n' > "$TSV"

TOTAL=$((BEFORE + FAULT + AFTER))
docker rm -f "$LOAD" > /dev/null 2>&1 || true
docker run -d --name "$LOAD" --network "$NET" "$TELEMETRYGEN" metrics --otlp-endpoint collector:4317 --otlp-insecure \
  --rate "$RATE" --duration "$((TOTAL + 10))s" > /dev/null || fail "부하(telemetrygen)를 못 띄웠다"
echo "== $MODE · 초당 $RATE 지표 · 평소 ${BEFORE}초 → 장애 ${FAULT}초 → 회복 ${AFTER}초 · 기록 $TSV"

start=$(date +%s)
phase=before
last=-1
fault_at=$BEFORE; recover_at=$((BEFORE + FAULT))   # 실제로 건 시각으로 아래에서 덮는다
# 시계로 박자를 잡는다 : 한 회차(게이지 셋 · 자기 점검 하나)가 1초를 넘으면 그 사이 초는 건너뛰고 기록의 t 는 실제 흐른 초다.
# 장애 · 되살림도 「그 초가 지났나」로 건다 : 회차가 늦어도 늦게 걸리지 않는다
while :; do
  t=$(($(date +%s) - start))
  [ "$t" -gt "$TOTAL" ] && break
  if [ "$t" -eq "$last" ]; then sleep 0.1; continue; fi
  last=$t
  if [ "$phase" = before ] && [ "$t" -ge "$BEFORE" ]; then
    phase=fault
    fault_at=$(($(date +%s) - start)) # 명령을 내리기 전에 찍는다 : compose stop 은 끝나는 데 몇 초 걸린다
    case "$MODE" in
      pause-clickhouse) $COMPOSE pause clickhouse > /dev/null ;;
      stop-ingester) $COMPOSE stop ingester > /dev/null ;;
    esac
    echo "-- ${fault_at}초 : 장애 시작"
  fi
  if [ "$phase" = fault ] && [ "$t" -ge $((BEFORE + FAULT)) ]; then
    phase=after
    recover_at=$(($(date +%s) - start)) # 되살리는 명령을 내린 시각
    recover
    echo "-- ${recover_at}초 : 되살림"
  fi
  printf '%s\t%s\t%s\t%s\t%s\t%s\n' "$t" "$phase" \
    "$(gauge monimo.ingester.consumer.lag.records "topic:$TOPIC")" \
    "$(gauge monimo.ingester.consumer.lag.age "topic:$TOPIC")" \
    "$(gauge monimo.ingester.consumer.lag.refresh.age)" \
    "$(selfcheck)" >> "$TSV"
done

# 요약 : 랙이 생긴 시점 · 장애 끝 무렵 크기 · 따라잡는 시간 (자기 점검 판정은 참고)
python3 - "$TSV" "$MODE" "$RATE" "$fault_at" "$recover_at" "$FAULT" "$OUT/summary.tsv" "$RUN" <<'PY'
import csv, os, sys
tsv, mode, rate, fault_at, recover_at, fault, summary, run = sys.argv[1:]
fault_at, recover_at, fault = int(fault_at), int(recover_at), int(fault)
rows = list(csv.DictReader(open(tsv), delimiter="\t"))
num = lambda v: float(v) if v not in ("", None) else None
phase = lambda p: [r for r in rows if r["phase"] == p]
# 평소에 밀린 시간이 얼마까지 나오나 (부하가 계속 들어와 0 이 아닐 수 있다). 이보다 1초 넘게 커지면 「랙이 생겼다」로 본다
baseline = max((num(r["lag_age_sec"]) or 0 for r in phase("before")), default=0)
onset = next((int(r["t"]) - fault_at for r in phase("fault") if (num(r["lag_age_sec"]) or 0) > baseline + 1), None)
last_fault = next((r for r in reversed(phase("fault")) if num(r["lag_records"]) is not None), None)
end_records = num(last_fault["lag_records"]) if last_fault else None
end_age = num(last_fault["lag_age_sec"]) if last_fault else None
# 자기 점검이 처음 ok=false 를 준 시점 (기준값(monimo.self-check.ingester-max-lag-age)이 정하는 값이라 참고로만 남긴다)
detect = next((int(r["t"]) - fault_at for r in phase("fault") if r["check_ok"] == "False"), None)
# 되살린 뒤 밀린 시간이 평소 수준(baseline + 1초 이하)으로 돌아온 첫 시점 = 다 따라잡은 시점
caught_up = next((int(r["t"]) - recover_at for r in phase("after") if num(r["lag_age_sec"]) is not None and num(r["lag_age_sec"]) <= baseline + 1), None)
before_ok = all(r["check_ok"] == "True" for r in phase("before"))
max_records = max((num(r["lag_records"]) or 0 for r in rows), default=0)
max_age = max((num(r["lag_age_sec"]) or 0 for r in rows), default=0)
errors = sorted({r["check_error"] for r in phase("fault") if r["check_error"]})
show = lambda v: "없음" if v is None else f"{v}초"
print(f"평소 : 밀린 시간 최대 {baseline:.1f}초 · 자기 점검 전부 ok {'yes' if before_ok else 'NO (기준선이 깨졌다. 결과로 쓰지 않는다)'}")
print(f"랙이 생김 : 장애 시작 뒤 {show(onset)} (밀린 시간이 평소보다 1초 넘게 커진 첫 시점)")
print(f"장애 끝 무렵 : 레코드 {end_records} · {end_age}초 밀림 (장애 {fault}초)")
print(f"따라잡음 : 되살린 뒤 {show(caught_up)} (밀린 시간이 평소 수준으로)")
print(f"가장 컸던 랙 : 레코드 {max_records:.0f} · {max_age:.1f}초")
print(f"참고 : 자기 점검 ok=false 는 장애 뒤 {show(detect)} (error={','.join(errors) or '-'}, 기준값(monimo.self-check.ingester-max-lag-age)이 정하는 값)")
new_file = not os.path.exists(summary)
with open(summary, "a") as f:
    if new_file:
        f.write("run\tmode\trate\tfault_sec\tbaseline_age_sec\tbefore_all_ok\tonset_sec\tend_records\tend_age_sec\tcaught_up_sec\tmax_lag_records\tmax_lag_age_sec\tcheck_false_sec\tcheck_errors\n")
    o = lambda v: "" if v is None else v
    f.write(f"{run}\t{mode}\t{rate}\t{fault}\t{baseline:.1f}\t{before_ok}\t{o(onset)}\t{o(end_records)}\t{o(end_age)}\t{o(caught_up)}\t{max_records:.0f}\t{max_age:.1f}\t{o(detect)}\t{','.join(errors)}\n")
PY
