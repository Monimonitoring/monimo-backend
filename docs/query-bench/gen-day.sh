#!/usr/bin/env bash
# 측정용 하루치를 넣는다 : ./gen-day.sh <며칠 전(0 = 최근 24시간)>
# 양 = 앱 인스턴스 500대(초당 5,000요청) · Collector 1% 샘플링 → 저장 요청 초당 50건, 로그는 샘플링 없이 초당 3,350줄, 지표는 파드 500대 × 60초
set -euo pipefail
cd "$(dirname "$0")"
DAY=$1 ANCHOR=${ANCHOR:?기준 시각 'YYYY-MM-DD HH:MM:SS'}
REQ=${REQ:-4320000} LOGS=${LOGS:-289440000}
ch() { docker exec -i monimo-dev-clickhouse-1 clickhouse-client --user monimo --password monimo --time; }
run() { sed -e "s/{DAY}/$DAY/g" -e "s/{ANCHOR}/$ANCHOR/g" -e "s/{N}/$2/g" -e "s/{H}/${3:-0}/g" "$1" | ch 2>&1 | sed "s/^/$1 day$DAY : /"; }
run gen-spans.sql "$REQ"
for h in $(seq 0 23); do run gen-metrics.sql 0 "$h" > /dev/null; done; echo "gen-metrics.sql day$DAY : 24시간 끝"
run gen-logs.sql "$LOGS"
