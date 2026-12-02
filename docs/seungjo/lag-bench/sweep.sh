#!/usr/bin/env bash
# 컨슈머 랙 3단계 a : 묶음 크기(max.poll.records)를 바꿔 가며 목표 500 인스턴스에서 처리 능력을 잰다 (#292).
#
#   TEMPLATES=... ./docs/seungjo/lag-bench/sweep.sh
#
# 크기마다 Ingester 를 그 값으로 다시 띄우고, 신호마다 ramp.sh 를 인스턴스 500 한 단계로 돌린다.
# 단계 사이는 reset (밀린 것을 버린다) : 묶기 전에는 비우는 데 1시간 넘게 걸렸기 때문이다.
# 처리 능력 = 들어오는 양 - 쌓이는 속도. 결과는 ramp.sh 가 남긴 폴더마다 summary.txt
set -uo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
cd "$HERE/../../.."

SIZES=${SIZES:-"50 100 250 500"}
SIGNALS=${SIGNALS:-"logs traces"}
STEPS=${STEPS:-500}
OUT=${OUT:-/tmp/monimo-lag-bench/sweep-$(date +%m%d%H%M)}
mkdir -p "$OUT"

for size in $SIZES; do
  echo "== max.poll.records $size"
  INGESTER_MAX_POLL_RECORDS=$size INGESTER_LAG_INTERVAL=2s \
    docker compose --profile ingester up -d --no-deps --no-build --wait ingester > /dev/null 2>&1 \
    || { echo "-- Ingester 를 못 띄웠다 : 멈춘다"; exit 1; }
  for signal in $SIGNALS; do
    SIGNAL=$signal STEPS="$STEPS" DRAIN=reset OUT="$OUT/size-$size" "$HERE/ramp.sh"
  done
done
echo "== 끝 : $OUT"
