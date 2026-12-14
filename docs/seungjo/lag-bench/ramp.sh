#!/usr/bin/env bash
# 컨슈머 랙 2단계 : 신호 하나씩 가짜 인스턴스 수를 올려 가며 랙이 생기는 지점을 찾는다 (plan.md 2단계).
#
#   SIGNAL=traces ./docs/seungjo/lag-bench/ramp.sh
#   SIGNAL=logs+traces+metrics LOADER=replay ...   (#312 : 세 신호를 같은 인스턴스 수로 동시에 넣는다. replay 만)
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

SIGNAL=${SIGNAL:?SIGNAL=traces|metrics|logs 또는 logs+traces+metrics}
SIGNALS=${SIGNAL//+/ }
STEPS=${STEPS:-"50 100 250 500 1000"}
STEP_SEC=${STEP_SEC:-180}
DRAIN_MAX=${DRAIN_MAX:-180}
WORKERS=${WORKERS:-6}
WAIT_MAX=${WAIT_MAX:-60}
# 단계 사이를 어떻게 비우나. wait = 랙 0 까지 기다린다(기본) · reset = Ingester 를 멈추고 그 신호 토픽 offset 을 끝으로 옮긴 뒤 다시 켠다.
# reset 은 밀린 레코드를 버린다(로컬 시험 데이터). 천장보다 훨씬 많이 들어와 비우는 데 1시간 넘게 걸리는 신호(로그 1초 주기)에 쓴다
DRAIN=${DRAIN:-wait}
# 부하 : loadgen = 가짜 인스턴스로 Collector 에 보낸다(기본) · replay = 떠 둔 raw 레코드를 Kafka 에 바로 넣는다 (#310, loadgen/replay.py)
LOADER=${LOADER:-loadgen}
# replay 의 프로듀서 압축 · 묶기 기다림 (#320). Collector 의 MONIMO_COLLECTOR_COMPRESSION_TYPE · LINGER_MS 와 같은 뜻
REPLAY_COMPRESSION=${REPLAY_COMPRESSION:-none}
REPLAY_LINGER_MS=${REPLAY_LINGER_MS:-5}
if [ "$LOADER" = replay ]; then
  POOL=${POOL:?replay.py dump 가 떠 둔 폴더}
  export LOADER
else
  [ "$SIGNALS" = "$SIGNAL" ] || { echo "-- 동시에 넣기는 LOADER=replay 만 된다"; exit 1; }
  TEMPLATES=${TEMPLATES:?원본 폴더 (capture.py 가 떠 둔 곳)}
fi
OUT=${OUT:-/tmp/monimo-lag-bench/ramp}
RUN=$(date +%m%d%H%M%S)
DIR="$OUT/$SIGNAL-$RUN"
mkdir -p "$DIR"
INGESTER=localhost:18082 # 랙 게이지는 그룹 전체를 재므로(ConsumerLagProbe) 첫 Ingester 하나만 읽는다
# Ingester 가 여러 대일 때 (#312 C) : 컨테이너 이름과 관리 포트를 같은 순서로 준다
INGESTERS=${INGESTERS:-monimo-dev-ingester-1}
INGESTER_PORTS=${INGESTER_PORTS:-18082}
# 인스턴스 하나가 만드는 raw 레코드/초 (2026-12-12 실측 : 인스턴스 500 · 120초 동안 오프셋 증가 logs 60,012 · traces 10,280 · metrics 1,091)
per_instance() {
  [ -n "${PER_INSTANCE_OVERRIDE:-}" ] && { echo "$PER_INSTANCE_OVERRIDE"; return; }
  case "$1" in logs) echo 1.0 ;; traces) echo 0.171 ;; metrics) echo 0.0182 ;; esac
}
# 부하 컨테이너 이름 : 신호마다 하나 (동시에 넣을 때 셋이 뜬다)
LOADGENS=""
for s in $SIGNALS; do LOADGENS="$LOADGENS monimo-lag-loadgen-$s"; done
TOPICS="raw.traces raw.metrics raw.logs"

gauge() { curl -fs --max-time 1 "http://$INGESTER/actuator/metrics/$1?tag=topic:$2" \
  | python3 -c 'import json,sys;print(json.load(sys.stdin)["measurements"][0]["value"])' 2> /dev/null || true; }
# Ingester JVM (#312 : 큰 묶음이 힙 · GC 를 얼마나 더 쓰나). 힙 사용 바이트 · GC 멈춤 누적 초
heap() { curl -fs --max-time 1 "http://localhost:$1/actuator/metrics/jvm.memory.used?tag=area:heap" \
  | python3 -c 'import json,sys;print(json.load(sys.stdin)["measurements"][0]["value"])' 2> /dev/null || true; }
gc_one() { curl -fs --max-time 1 "http://localhost:$1/actuator/metrics/jvm.gc.pause" \
  | python3 -c 'import json,sys;print(next(m["value"] for m in json.load(sys.stdin)["measurements"] if m["statistic"]=="TOTAL_TIME"))' 2> /dev/null || echo 0; }
# 모든 Ingester 의 GC 누적 초 합. 재시작하면 0 부터 다시 세므로 재시작 칸을 같이 본다
gc_total() { local s=0; for p in $INGESTER_PORTS; do s=$(python3 -c "print($s + $(gc_one "$p"))"); done; echo "$s"; }
# 재시작 횟수 합 (#312 : 메모리 한도를 넘으면 OOMKilled 로 죽고 다시 뜬다)
restarts() { local s=0; for c in $INGESTERS; do s=$((s + $(docker inspect -f '{{.RestartCount}}' "$c" 2> /dev/null || echo 0))); done; echo "$s"; }
ch() { docker exec monimo-dev-clickhouse-1 clickhouse-client --user monimo --password monimo -q "$1" < /dev/null 2> /dev/null; }
lag_zero() { for t in $TOPICS; do [ "$(gauge monimo.ingester.consumer.lag.records "$t")" = "0.0" ] || return 1; done; }
reset_lag() {
  # shellcheck disable=SC2086
  docker stop $INGESTERS > /dev/null
  # Ingester 를 멈춘 직후에는 그룹이 PreparingRebalance 라 리셋을 거부한다. 빌 때까지 다시 시도하고, 끝내 안 되면 멈춘다
  # (2026-11-30 첫 시도는 결과를 버려서 실패를 몰랐고, 앞 단계 랙이 섞였다)
  ok=0
  for _ in $(seq 1 120); do
    # shellcheck disable=SC2046
    docker exec monimo-dev-kafka-1 /opt/kafka/bin/kafka-consumer-groups.sh --bootstrap-server localhost:29092 \
      --group ingester --reset-offsets --to-latest $(for s in $SIGNALS; do printf -- '--topic raw.%s ' "$s"; done) \
      --execute 2>&1 | grep -q "raw\." && { ok=1; break; }
    sleep 1
  done
  # shellcheck disable=SC2086
  docker start $INGESTERS > /dev/null
  [ "$ok" -eq 1 ] || { echo "-- offset 리셋 실패 : 멈춘다"; exit 1; }
  for _ in $(seq 1 120); do lag_zero && return 0; sleep 1; done
}

printf 'step\tinstances\tt\ttopic\tlag_records\tlag_age_sec\n' > "$DIR/lag.tsv"
printf 'step\tinstances\tt\tcontainer\tcpu_pct\tmem\n' > "$DIR/cpu.tsv"
printf 'step\tinstances\tphase\tseconds\n' > "$DIR/steps.tsv"
printf 'step\tinstances\tt\theap_bytes\tcontainer\n' > "$DIR/jvm.tsv"
echo "== $SIGNAL · 단계 $STEPS · 단계마다 ${STEP_SEC}초 · 기록 $DIR"

for n in $STEPS; do
  # 시작 전 랙 0 (앞 단계가 섞이지 않게)
  for _ in $(seq 1 "$DRAIN_MAX"); do lag_zero && break; sleep 1; done
  start=$(date +%s)
  gc0=$(gc_total)
  rs0=$(restarts)
  # shellcheck disable=SC2086
  docker rm -f $LOADGENS > /dev/null 2>&1
  if [ "$LOADER" = replay ]; then
    # Collector 를 건너뛰고 raw 토픽에 직접 넣는다 (#310). 인스턴스 하나의 레코드/초는 500 인스턴스 실측에서 나눈 값
    for s in $SIGNALS; do
      rate=$(python3 -c "print($n * $(per_instance "$s"))")
      docker run -d --name "monimo-lag-loadgen-$s" --network monimo-dev -v "$POOL:/pool" -v "$DIR:/out" \
        monimo-lag-loadgen:dev replay.py replay --signal "$s" --rate "$rate" --duration "$STEP_SEC" \
        --stats "/out/loadgen-$n-$s.tsv" --compression "$REPLAY_COMPRESSION" --linger-ms "$REPLAY_LINGER_MS" > /dev/null \
        || { echo "-- 부하 도구를 못 띄웠다 : 멈춘다"; exit 1; }
    done
  else
    docker run -d --name "monimo-lag-loadgen-$SIGNAL" --network monimo-dev -v "$TEMPLATES:/templates" -v "$DIR:/out" \
      monimo-lag-loadgen:dev loadgen.py --instances "$n" --signals "$SIGNAL" --duration "$STEP_SEC" \
      --workers "$WORKERS" --stats "/out/loadgen-$n-$SIGNAL.tsv" > /dev/null
  fi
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
      set -- $INGESTER_PORTS
      for c in $INGESTERS; do printf '%s\t%s\t%s\t%s\t%s\n' "$n" "$n" "$t" "$(heap "$1")" "$c" >> "$DIR/jvm.tsv"; shift; done
      # shellcheck disable=SC2086
      docker stats --no-stream --format '{{.Name}}\t{{.CPUPerc}}\t{{.MemUsage}}' \
        $LOADGENS monimo-dev-collector-1 monimo-dev-kafka-1 $INGESTERS monimo-dev-clickhouse-1 2> /dev/null \
        | sed "s/^/$n\t$n\t$t\t/; s/%//" >> "$DIR/cpu.tsv" &
    fi
  done
  wait
  # 부하 도구가 끝나기를 최대 WAIT_MAX 초만 기다린다. 넘으면 끄고 「도구 멈춤」으로 남긴다 (한 단계가 멈춰 측정 전체가 서지 않게)
  stuck=1
  for _ in $(seq 1 "$WAIT_MAX"); do
    running=0
    for c in $LOADGENS; do [ "$(docker inspect -f '{{.State.Running}}' "$c" 2> /dev/null)" = "true" ] && running=1; done
    [ "$running" -eq 0 ] && { stuck=0; break; }
    sleep 1
  done
  if [ "$stuck" -eq 1 ]; then
    printf '%s\t%s\tloadgen_stuck\t%s\n' "$n" "$n" "$WAIT_MAX" >> "$DIR/steps.tsv"
    echo "-- 인스턴스 $n : 부하 도구가 ${WAIT_MAX}초 안에 안 끝나 강제로 끈다"
  fi
  for c in $LOADGENS; do docker logs "$c" > "$DIR/loadgen-$n-${c#monimo-lag-loadgen-}.log" 2>&1; done
  # shellcheck disable=SC2086
  docker rm -f $LOADGENS > /dev/null 2>&1
  printf '%s\t%s\tgc_sec\t%s\n' "$n" "$n" "$(python3 -c "print(round(max($(gc_total) - $gc0, 0), 3))")" >> "$DIR/steps.tsv"
  printf '%s\t%s\trestarts\t%s\n' "$n" "$n" "$(($(restarts) - rs0))" >> "$DIR/steps.tsv"
  # ClickHouse insert 한 번에 걸린 시간 (이 단계 동안)
  ch "SELECT '$n', tables[1], count(), round(avg(query_duration_ms),1), quantile(0.95)(query_duration_ms), max(query_duration_ms),
      round(avg(written_rows)), round(sum(ProfileEvents['OSCPUVirtualTimeMicroseconds']) / 1e6, 1)
      FROM system.query_log WHERE type = 'QueryFinish' AND query_kind = 'Insert' AND event_time >= toDateTime($start)
      AND event_time < toDateTime($start + $STEP_SEC) GROUP BY tables[1] FORMAT TSV" >> "$DIR/inserts.tsv"
  # 머지 횟수 · 걸린 시간 합 (#312 : insert 가 잘수록 머지가 느는지)
  ch "SELECT '$n', table, count(), round(sum(duration_ms) / 1000, 1) FROM system.part_log WHERE event_type = 'MergeParts'
      AND database = 'monimo' AND event_time >= toDateTime($start) AND event_time < toDateTime($start + $STEP_SEC)
      GROUP BY table FORMAT TSV" >> "$DIR/merges.tsv"
  ch "SELECT '$n', table, count() FROM system.parts WHERE active AND database = 'monimo' AND table IN ('spans','metrics_raw','logs') GROUP BY table FORMAT TSV" >> "$DIR/parts.tsv"
  printf '%s\t%s\tload\t%s\n' "$n" "$n" "$STEP_SEC" >> "$DIR/steps.tsv"
  # 다 비우는 데 걸린 시간 (reset 이면 밀린 수만 남기고 버린다)
  d0=$(date +%s)
  if [ "$DRAIN" = reset ]; then
    for s in $SIGNALS; do
      printf '%s\t%s\tleft_records_%s\t%s\n' "$n" "$n" "$s" "$(gauge monimo.ingester.consumer.lag.records "raw.$s")" >> "$DIR/steps.tsv"
    done
    reset_lag
    printf '%s\t%s\treset\t%s\n' "$n" "$n" "$(($(date +%s) - d0))" >> "$DIR/steps.tsv"
  else
    for _ in $(seq 1 "$DRAIN_MAX"); do lag_zero && break; sleep 1; done
    printf '%s\t%s\tdrain\t%s\n' "$n" "$n" "$(($(date +%s) - d0))" >> "$DIR/steps.tsv"
  fi
  echo "-- 인스턴스 $n 끝 ($DRAIN $(($(date +%s) - d0))초)"
done

: > "$DIR/summary.txt"
export INGESTERS
for s in $SIGNALS; do
  [ "$LOADER" = replay ] && export PER_INSTANCE=$(per_instance "$s")
  python3 "$HERE/ramp_summary.py" "$DIR" "$s" | tee -a "$DIR/summary.txt"
done
