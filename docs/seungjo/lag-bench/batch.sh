#!/usr/bin/env bash
# 묶음 설정에 따라 insert 횟수 · ClickHouse 부담 · 랙이 어떻게 바뀌나 (#312, 5단계).
#
#   POOL=<replay.py dump 폴더> ./docs/seungjo/lag-bench/batch.sh
#
# 설정(CONFIGS)마다 Ingester 를 그 묶음 설정으로 다시 켜고, 신호마다 ramp.sh 를 replay 부하로 돌린다.
# 파티션은 모두 1개 그대로 둔다 : 묶음만으로 한계가 얼마나 오르는지 본다 (#310 은 파티션만 바꿨다)
# 끝나면 Ingester 를 기본 설정으로 다시 켠다
set -uo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
cd "$HERE/../../.."
POOL=${POOL:?replay.py dump 가 떠 둔 폴더}
# 이름:max-poll-records:fetch.min.bytes:fetch.max.wait:max.partition.fetch.bytes
CONFIGS=${CONFIGS:-"base:500:1B:500ms:1048576 poll2k:2000:1B:500ms:8388608 min1m:2000:1MB:500ms:8388608 min4m-1s:5000:4MB:1s:16777216"}
# 신호:단계. logs 는 파티션 1 이 무너진 구간, traces · metrics 는 ClickHouse 부담을 보려고 양 끝만
# 신호를 + 로 이으면 같은 인스턴스 수로 동시에 넣는다 (예 logs+traces+metrics:10000)
PLAN=${PLAN:-"logs:6500,8500,10000 traces:3000,10000 metrics:3000,10000"}
# 같은 설정 · 계획을 몇 번 돌리나. 2 이상이면 결과가 <설정>/r1, r2 … 로 갈린다 (잡음인지 보려고)
REPEAT=${REPEAT:-1}
OUT=${OUT:-/tmp/monimo-lag-bench/batch-$(date +%m%d%H%M)}
mkdir -p "$OUT" && OUT=$(cd "$OUT" && pwd) # docker -v 는 절대 경로만 폴더로 본다 (#310)

ingester() { # $1 max-poll $2 min-bytes $3 max-wait $4 partition-fetch
  INGESTER_MAX_POLL_RECORDS=$1 INGESTER_FETCH_MIN_BYTES=$2 INGESTER_FETCH_MAX_WAIT=$3 INGESTER_MAX_PARTITION_FETCH_BYTES=$4 \
    INGESTER_CONCURRENCY=1 INGESTER_LAG_INTERVAL=2s \
    docker compose --profile ingester up -d --no-deps --no-build --force-recreate --wait ingester > /dev/null 2>&1 \
    || { echo "-- Ingester 를 못 띄웠다"; exit 1; }
}
trap 'ingester 500 1B 500ms 1048576; echo "== Ingester 를 기본 묶음 설정으로 되돌렸다"' EXIT

for i in $(seq 1 "$REPEAT"); do
  for c in $CONFIGS; do
    IFS=: read -r name poll minb wait pfetch <<< "$c"
    ingester "$poll" "$minb" "$wait" "$pfetch"
    out="$OUT/$name"
    [ "$REPEAT" -gt 1 ] && out="$out/r$i"
    echo "== $name (회차 $i/$REPEAT) : max-poll $poll · fetch.min.bytes $minb · fetch.max.wait $wait · partition.fetch $pfetch"
    for p in $PLAN; do
      s=${p%%:*} steps=${p#*:}
      SIGNAL=$s LOADER=replay POOL="$POOL" STEPS="${steps//,/ }" DRAIN=reset \
        OUT="$out" "$HERE/ramp.sh"
    done
  done
done
echo "== 끝 : $OUT"
