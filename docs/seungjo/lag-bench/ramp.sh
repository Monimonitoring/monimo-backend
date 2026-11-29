#!/usr/bin/env bash
# 컨슈머 랙 2단계 : 신호 하나씩 가짜 인스턴스 수를 올려 가며 랙이 생기는 지점을 찾는다 (plan.md 2단계).
#
#   SIGNAL=traces ./docs/seungjo/lag-bench/ramp.sh
#
# 단계마다 부하 도구(loadgen)를 STEP_SEC 동안 돌리고, 1초마다 세 토픽의 랙 · 5초마다 컨테이너 CPU 를 남긴다.
# 단계가 끝나면 랙이 0 으로 내려올 때까지(최대 DRAIN_MAX 초) 기다려 다음 단계와 섞이지 않게 한다. 그 시간도 남긴다.
# 나머지 두 신호는 평소 그대로다 (떠 있는 쇼핑몰 · 우리 모듈이 보내는 양).
#
# 먼저 할 것
#   - loadgen 이미지 · 원본(templates) · 가짜 서비스 등록 (loadgen/README.md)
#   - 랙 재는 주기 2초 : INGESTER_LAG_INTERVAL=2s docker compose --profile collector --profile ingester --profile api-server up -d --wait ingester
set -uo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
cd "$HERE/../../.."

SIGNAL=${SIGNAL:?SIGNAL=traces|metrics|logs}
STEPS=${STEPS:-"50 100 250 500 1000"}
STEP_SEC=${STEP_SEC:-180}
DRAIN_MAX=${DRAIN_MAX:-180}
WORKERS=${WORKERS:-6}
WAIT_MAX=${WAIT_MAX:-60}
TEMPLATES=${TEMPLATES:?원본 폴더 (capture.py 가 떠 둔 곳)}
OUT=${OUT:-/tmp/monimo-lag-bench/ramp}
RUN=$(date +%m%d%H%M%S)
DIR="$OUT/$SIGNAL-$RUN"
mkdir -p "$DIR"
INGESTER=localhost:18082
TOPICS="raw.traces raw.metrics raw.logs"

gauge() { curl -fs --max-time 1 "http://$INGESTER/actuator/metrics/$1?tag=topic:$2" \
  | python3 -c 'import json,sys;print(json.load(sys.stdin)["measurements"][0]["value"])' 2> /dev/null || true; }
ch() { docker exec monimo-dev-clickhouse-1 clickhouse-client --user monimo --password monimo -q "$1" < /dev/null 2> /dev/null; }
lag_zero() { for t in $TOPICS; do [ "$(gauge monimo.ingester.consumer.lag.records "$t")" = "0.0" ] || return 1; done; }

printf 'step\tinstances\tt\ttopic\tlag_records\tlag_age_sec\n' > "$DIR/lag.tsv"
printf 'step\tinstances\tt\tcontainer\tcpu_pct\tmem\n' > "$DIR/cpu.tsv"
printf 'step\tinstances\tphase\tseconds\n' > "$DIR/steps.tsv"
echo "== $SIGNAL · 단계 $STEPS · 단계마다 ${STEP_SEC}초 · 기록 $DIR"

for n in $STEPS; do
  # 시작 전 랙 0 (앞 단계가 섞이지 않게)
  for _ in $(seq 1 "$DRAIN_MAX"); do lag_zero && break; sleep 1; done
  start=$(date +%s)
  docker rm -f monimo-lag-loadgen > /dev/null 2>&1
  docker run -d --name monimo-lag-loadgen --network monimo-dev -v "$TEMPLATES:/templates" -v "$DIR:/out" \
    monimo-lag-loadgen:dev loadgen.py --instances "$n" --signals "$SIGNAL" --duration "$STEP_SEC" \
    --workers "$WORKERS" --stats "/out/loadgen-$n.tsv" > /dev/null
  echo "-- 인스턴스 $n 시작"
  last=-1
  while :; do
    t=$(($(date +%s) - start))
    [ "$t" -ge "$STEP_SEC" ] && break
    if [ "$t" -eq "$last" ]; then sleep 0.1; continue; fi
    last=$t
    for tp in $TOPICS; do
      printf '%s\t%s\t%s\t%s\t%s\t%s\n' "$n" "$n" "$t" "$tp" "$(gauge monimo.ingester.consumer.lag.records "$tp")" \
        "$(gauge monimo.ingester.consumer.lag.age "$tp")" >> "$DIR/lag.tsv"
    done
    if [ $((t % 5)) -eq 0 ]; then
      docker stats --no-stream --format '{{.Name}}\t{{.CPUPerc}}\t{{.MemUsage}}' \
        monimo-lag-loadgen monimo-dev-collector-1 monimo-dev-kafka-1 monimo-dev-ingester-1 monimo-dev-clickhouse-1 2> /dev/null \
        | sed "s/^/$n\t$n\t$t\t/; s/%//" >> "$DIR/cpu.tsv" &
    fi
  done
  wait
  # 부하 도구가 끝나기를 최대 WAIT_MAX 초만 기다린다. 넘으면 끄고 「도구 멈춤」으로 남긴다 (한 단계가 멈춰 측정 전체가 서지 않게)
  stuck=1
  for _ in $(seq 1 "$WAIT_MAX"); do
    [ "$(docker inspect -f '{{.State.Running}}' monimo-lag-loadgen 2> /dev/null)" = "true" ] || { stuck=0; break; }
    sleep 1
  done
  if [ "$stuck" -eq 1 ]; then
    printf '%s\t%s\tloadgen_stuck\t%s\n' "$n" "$n" "$WAIT_MAX" >> "$DIR/steps.tsv"
    echo "-- 인스턴스 $n : 부하 도구가 ${WAIT_MAX}초 안에 안 끝나 강제로 끈다"
  fi
  docker logs monimo-lag-loadgen > "$DIR/loadgen-$n.log" 2>&1
  docker rm -f monimo-lag-loadgen > /dev/null 2>&1
  # ClickHouse insert 한 번에 걸린 시간 (이 단계 동안)
  ch "SELECT '$n', tables[1], count(), round(avg(query_duration_ms),1), quantile(0.95)(query_duration_ms), max(query_duration_ms)
      FROM system.query_log WHERE type = 'QueryFinish' AND query_kind = 'Insert' AND event_time >= toDateTime($start)
      AND event_time < toDateTime($start + $STEP_SEC) GROUP BY tables[1] FORMAT TSV" >> "$DIR/inserts.tsv"
  ch "SELECT '$n', table, count() FROM system.parts WHERE active AND database = 'monimo' AND table IN ('spans','metrics_raw','logs') GROUP BY table FORMAT TSV" >> "$DIR/parts.tsv"
  printf '%s\t%s\tload\t%s\n' "$n" "$n" "$STEP_SEC" >> "$DIR/steps.tsv"
  # 다 비우는 데 걸린 시간
  d0=$(date +%s)
  for _ in $(seq 1 "$DRAIN_MAX"); do lag_zero && break; sleep 1; done
  printf '%s\t%s\tdrain\t%s\n' "$n" "$n" "$(($(date +%s) - d0))" >> "$DIR/steps.tsv"
  echo "-- 인스턴스 $n 끝 (비우기 $(($(date +%s) - d0))초)"
done

python3 "$HERE/ramp_summary.py" "$DIR" "$SIGNAL" | tee "$DIR/summary.txt"
