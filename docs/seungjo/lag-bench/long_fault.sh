#!/usr/bin/env bash
# 긴 ClickHouse 장애 (#300, ADR #78) : lag_fault.sh 의 pause-clickhouse 를 길게(기본 15분) 걸고, 그 앞뒤로
# 「raw.dlq 로 간 것 · 잃은 것 · 두 번 들어간 것」 을 세고, 장애 동안 재시도 지표를 5초마다 남긴다.
#
#   ./docs/seungjo/lag-bench/long_fault.sh                 15분 정지
#   FAULT=660 ./docs/seungjo/lag-bench/long_fault.sh       11분 정지 (#300 전 코드는 10분에 raw.dlq 로 보낸다)
#
# 준비는 lag_fault.sh 와 같다 (compose 로 collector · ingester · api-server 가 떠 있어야 한다)
# 결과 : $OUT/long-<시각>/ 에 lag-*.tsv(lag_fault.sh) · retry.tsv(5초마다) · result.txt(앞뒤 대조)
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
cd "$HERE/../../.."
[ -f .env ] && set -a && . ./.env && set +a

FAULT=${FAULT:-900}
AFTER=${AFTER:-180}
RATE=${RATE:-20}
OUT=${OUT:-/tmp/monimo-lag-bench}/long-$(date +%m%d%H%M%S)
COLLECTOR=localhost:${COLLECTOR_MANAGEMENT_PORT:-18081}
INGESTER=localhost:${INGESTER_MANAGEMENT_PORT:-18082}
mkdir -p "$OUT"

# 값 하나. 지표가 없으면(옛 코드) 빈 칸
value() {   # $1 = 주소, $2 = 지표 이름, $3 = tag 들 (없으면 빈 글자, 여럿이면 &tag= 로 잇는다)
  local q=""; [ -n "${3:-}" ] && q="?tag=$3"
  curl -fs --max-time 2 "http://$1/actuator/metrics/$2$q" 2> /dev/null \
    | python3 -c 'import json,sys; print(json.load(sys.stdin)["measurements"][0]["value"])' 2> /dev/null || true
}
ch() {
  docker compose exec -T clickhouse bash -c \
    'clickhouse-client --user "$CLICKHOUSE_USER" --password "$CLICKHOUSE_PASSWORD" --query "'"$1"'"'
}
# 받은 수(Collector) · 넣은 수(Ingester, 넣고 커밋한 뒤에만 오른다) · raw.dlq 로 보낸 수 · 부하가 넣은 줄 수.
# 표 전체 줄 수는 대조에 못 쓴다 : 우리 서비스 자신의 지표(JVM · Kafka 클라이언트)도 같은 길로 들어오고 지표 하나가 여러 줄이 된다.
# 부하(telemetrygen)는 지표 하나가 한 줄이라 「보낸 수 = 줄 수」 로 맞춰 볼 수 있다
snapshot() {
  echo "received=$(value "$COLLECTOR" monimo.collector.otlp.received signal:metrics)"
  echo "consumed=$(value "$INGESTER" monimo.ingester.raw.consumed signal:metrics)"
  echo "dlq=$(value "$INGESTER" monimo.ingester.dlq)"
  echo "load_rows=$(ch "SELECT count() FROM monimo.metrics_raw WHERE service_name = 'telemetrygen'")"
}

snapshot > "$OUT/before.txt"
since=$(date -u +%Y-%m-%dT%H:%M:%SZ)

# 재시도 지표를 5초마다. lag_fault.sh 와 따로 돈다 (그쪽 한 회차가 1초를 넘지 않게)
(
  printf 't\twaiting_transient\twaiting_unknown\tattempts_transient\tattempts_unknown\tdlq\n'
  start=$(date +%s)
  while :; do
    printf '%s\t%s\t%s\t%s\t%s\t%s\n' "$(($(date +%s) - start))" \
      "$(value "$INGESTER" monimo.ingester.retry.waiting.seconds 'topic:raw.metrics&tag=reason:transient')" \
      "$(value "$INGESTER" monimo.ingester.retry.waiting.seconds 'topic:raw.metrics&tag=reason:unknown')" \
      "$(value "$INGESTER" monimo.ingester.retry.attempts 'topic:raw.metrics&tag=reason:transient')" \
      "$(value "$INGESTER" monimo.ingester.retry.attempts 'topic:raw.metrics&tag=reason:unknown')" \
      "$(value "$INGESTER" monimo.ingester.dlq)"
    sleep 5
  done
) > "$OUT/retry.tsv" &
sampler=$!
trap 'pkill -P $sampler 2> /dev/null; kill $sampler 2> /dev/null || true' EXIT
disown $sampler   # 끝낼 때 「Terminated」 줄이 찍히지 않게

MODE=pause-clickhouse FAULT=$FAULT AFTER=$AFTER RATE=$RATE OUT=$OUT "$HERE/lag_fault.sh" | tee "$OUT/lag_fault.txt"
kill $sampler 2> /dev/null || true

# 부하가 끝나고 밀린 것이 다 들어갈 때까지 (최대 2분)
for _ in $(seq 1 120); do
  [ "$(value "$INGESTER" monimo.ingester.consumer.lag.records topic:raw.metrics)" = "0.0" ] && break
  sleep 1
done
sleep 12   # 랙 게이지는 10초마다 잰다 : 한 번 더 지나가게
snapshot > "$OUT/after.txt"
# 같은 줄이 두 번 들어갔나. 이 회차 동안 들어온 줄 전체에서 센다 (묶음이 두 번 들어가면 줄 전체가 똑같이 겹친다)
echo "dup=$(ch "SELECT count() - uniqExact(ts, agent_id, metric_name, series_hash, value) FROM monimo.metrics_raw WHERE ts >= parseDateTimeBestEffort('$since')")" >> "$OUT/after.txt"

python3 - "$OUT" "$RATE" "$((30 + FAULT + AFTER))" <<'PY' | tee "$OUT/result.txt"
import csv, sys
out, rate, seconds = sys.argv[1], int(sys.argv[2]), int(sys.argv[3])
read = lambda f: {k: float(v) if v else None for k, v in (l.strip().split("=", 1) for l in open(f"{out}/{f}"))}
b, a = read("before.txt"), read("after.txt")
d = {k: (a[k] or 0) - (b[k] or 0) for k in b}
rows = list(csv.DictReader(open(f"{out}/retry.tsv"), delimiter="\t"))
peak = max((float(r["waiting_transient"]) for r in rows if r["waiting_transient"]), default=None)
last = next((r["waiting_transient"] for r in reversed(rows) if r["waiting_transient"]), None)
print(f"Collector 가 받은 지표     : {d['received']:.0f}")
print(f"Ingester 가 넣은 지표      : {d['consumed']:.0f}   (받은 것과 같아야 한다. 모자라면 유실 또는 raw.dlq)")
print(f"raw.dlq 로 보낸 메시지     : {d['dlq']:.0f}")
print(f"부하가 보낸 지표 (계산)    : {rate * seconds}   (초당 {rate} × {seconds}초. 부하는 측정이 끝날 때 꺼져서 대략이다)")
print(f"부하가 넣은 줄             : {d['load_rows']:.0f}   (위와 거의 같아야 한다)")
print(f"두 번 들어간 줄            : {a['dup'] if a['dup'] is None else format(a['dup'], '.0f')}   (None 이면 못 읽었다)")
print(f"막힌 시간 최대 (transient) : {'지표 없음 (옛 코드)' if peak is None else f'{peak:.0f}초'} · 끝난 뒤 {last}")
PY
echo "-- 리밸런스 로그 (없어야 한다)"
docker compose logs --since "$since" ingester 2> /dev/null | grep -ciE "partitions revoked|Revoke previously assigned" || true
echo "== 끝 : $OUT"
