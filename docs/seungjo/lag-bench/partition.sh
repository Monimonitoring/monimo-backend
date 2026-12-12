#!/usr/bin/env bash
# 파티션 수에 따라 Ingester 가 어디까지 버티나 (#310, 4-2).
#
#   POOL=<replay.py dump 폴더> SIGNALS="logs traces metrics" PARTS="1 3 6" STEPS="3000 5000 6500 8500 10000" ./docs/seungjo/lag-bench/partition.sh
#
# 파티션 수마다
#   1. Ingester 를 멈추고 그 신호의 raw 토픽을 지우고 그 수로 다시 만든다 (파티션은 줄일 수 없어서 지우고 만든다. **로컬 시험 데이터만**)
#   2. Ingester 를 concurrency = 파티션 수로 다시 켠다 (파드 1대, 리스너 안 컨슈머 N개)
#   3. ramp.sh 를 replay 부하로 돌린다 : Collector 를 건너뛰고 Kafka 에 직접 넣는다
# 끝나면 토픽을 파티션 1개로 되돌리고 Ingester 를 concurrency 1 로 다시 켠다
set -uo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
cd "$HERE/../../.."
POOL=${POOL:?replay.py dump 가 떠 둔 폴더}
SIGNALS=${SIGNALS:-"logs traces metrics"}
PARTS=${PARTS:-"1 3 6"}
STEPS=${STEPS:-"3000 5000 6500 8500 10000"}
OUT=${OUT:-/tmp/monimo-lag-bench/partition-$(date +%m%d%H%M)}
K=/opt/kafka/bin/kafka-topics.sh
# docker -v 는 절대 경로만 폴더로 본다. 상대 경로면 부하 컨테이너가 안 떠서 부하 없이 시간만 흐른다 (2026-12-12 첫 회차가 그렇게 전부 버려졌다)
mkdir -p "$OUT" && OUT=$(cd "$OUT" && pwd)

recreate() { # $1 토픽 $2 파티션 수
  docker exec monimo-dev-kafka-1 $K --bootstrap-server localhost:29092 --delete --topic "$1" > /dev/null 2>&1
  for _ in $(seq 1 60); do
    docker exec monimo-dev-kafka-1 $K --bootstrap-server localhost:29092 --create --topic "$1" --partitions "$2" \
      --replication-factor 1 --config retention.ms=604800000 > /dev/null 2>&1 && return 0
    sleep 1 # 지우기가 끝나기 전에는 만들기를 거부한다
  done
  echo "-- $1 를 다시 못 만들었다"; exit 1
}

ingester() { # $1 concurrency
  INGESTER_CONCURRENCY=$1 INGESTER_LAG_INTERVAL=2s INGESTER_MAX_POLL_RECORDS=500 \
    docker compose --profile ingester up -d --no-deps --no-build --force-recreate --wait ingester > /dev/null 2>&1 \
    || { echo "-- Ingester 를 못 띄웠다"; exit 1; }
}

restore() {
  docker stop monimo-dev-ingester-1 > /dev/null 2>&1
  for s in $SIGNALS; do recreate "raw.$s" 1; done
  ingester 1
  echo "== 토픽을 파티션 1개로 · Ingester 를 concurrency 1 로 되돌렸다"
}
trap restore EXIT

mkdir -p "$OUT"
for p in $PARTS; do
  docker stop monimo-dev-ingester-1 > /dev/null
  for s in $SIGNALS; do recreate "raw.$s" "$p"; done
  ingester "$p"
  echo "== 파티션 $p · concurrency $p"
  for s in $SIGNALS; do
    SIGNAL=$s LOADER=replay POOL="$POOL" STEPS="$STEPS" DRAIN=reset WORKERS=${WORKERS:-2} \
      OUT="$OUT/p$p" "$HERE/ramp.sh"
  done
done
echo "== 끝 : $OUT"
