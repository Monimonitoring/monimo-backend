#!/usr/bin/env bash
# 자기 점검의 원인 칸(#302, ADR #79)이 실제로 실리는지 본다 : 지표를 초당 20개 넣는 동안 ClickHouse 를 멈췄다 되살리고,
# 5초마다 자기 점검의 ingester 항목을 적는다.
#   ./docs/seungjo/302-selfcheck-retry-cause/measure.sh > docs/seungjo/302-selfcheck-retry-cause/result.tsv
# 준비 : docker compose --profile collector --profile ingester --profile api-server up -d --wait --build
set -euo pipefail
cd "$(dirname "$0")/../../.."
[ -f .env ] && set -a && . ./.env && set +a
BEFORE=${BEFORE:-20}; FAULT=${FAULT:-120}; AFTER=${AFTER:-60}
API=localhost:${API_SERVER_HTTP_PORT:-8080}
TOKEN=${MONIMO_INTERNAL_TOKEN:-local-internal-token}
LOAD=monimo-selfcheck-load
COMPOSE="docker compose --profile collector --profile ingester --profile api-server"
cleanup() { $COMPOSE unpause clickhouse > /dev/null 2>&1 || true; docker rm -f $LOAD > /dev/null 2>&1 || true; }
trap cleanup EXIT
docker rm -f $LOAD > /dev/null 2>&1 || true
docker run -d --name $LOAD --network monimo-dev ghcr.io/open-telemetry/opentelemetry-collector-contrib/telemetrygen:v0.161.0 \
  metrics --otlp-endpoint collector:4317 --otlp-insecure --rate 20 --duration "$((BEFORE + FAULT + AFTER + 10))s" > /dev/null
printf 't\tphase\tok\tage_sec\ttopic\tlag_records\tretrying_sec\tretry_reason\terror\n'
start=$(date +%s); phase=before
while :; do
  t=$(($(date +%s) - start)); [ "$t" -gt $((BEFORE + FAULT + AFTER)) ] && break
  if [ $phase = before ] && [ "$t" -ge "$BEFORE" ]; then phase=fault; $COMPOSE pause clickhouse > /dev/null 2>&1; fi
  if [ $phase = fault ] && [ "$t" -ge $((BEFORE + FAULT)) ]; then phase=after; $COMPOSE unpause clickhouse > /dev/null 2>&1; fi
  printf '%s\t%s\t' "$t" "$phase"
  curl -fs --max-time 9 -H "X-Internal-Token: $TOKEN" "http://$API/api/v1/internal/self-check" \
    | python3 -c 'import json,sys; i=json.load(sys.stdin)["data"]["ingester"]; print("\t".join("" if i.get(k) is None else str(i.get(k)) for k in ("ok","age_sec","topic","lag_records","retrying_sec","retry_reason","error")))' 2> /dev/null \
    || echo "(못 읽음)"
  sleep 5
done
