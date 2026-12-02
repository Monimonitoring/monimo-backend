#!/usr/bin/env bash
# 컨슈머 랙 3단계 : 묶음 500 으로 고정하고 인스턴스를 올려 한계와 G3(목표의 3배 = 1,500)를 본다 (#292).
#   TEMPLATES=... ./docs/seungjo/lag-bench/limit.sh
set -uo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
cd "$HERE/../../.."
SIGNALS=${SIGNALS:-"logs traces"}
STEPS=${STEPS:-"1000 1500 2000 3000"}
OUT=${OUT:-/tmp/monimo-lag-bench/limit-$(date +%m%d%H%M)}
INGESTER_MAX_POLL_RECORDS=500 INGESTER_LAG_INTERVAL=2s \
  docker compose --profile ingester up -d --no-deps --no-build --wait ingester > /dev/null 2>&1 || { echo "-- Ingester 를 못 띄웠다"; exit 1; }
for signal in $SIGNALS; do
  SIGNAL=$signal STEPS="$STEPS" DRAIN=reset WORKERS=${WORKERS:-12} OUT="$OUT" "$HERE/ramp.sh"
done
echo "== 끝 : $OUT"
