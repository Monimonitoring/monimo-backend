#!/usr/bin/env bash
# G5 : Ingester 를 다시 띄울 때(배포 · 재시작) 랙이 얼마나 생기고, 자기 점검이 잘못 울리는지 잰다 (ADR #77).
#
#   TEMPLATES=... ./docs/seungjo/lag-bench/restart_lag.sh
#
# 목표 부하(로그 · 인스턴스 500)를 넣는 동안 GAP 초마다 Ingester 를 다시 띄운다.
#   restart : docker restart (SIGTERM, 배포와 같다) · kill : kill -9 뒤 start (갑자기 죽음)
# 1초마다 세 토픽 중 가장 늦은 lag.age 와 자기 점검 ingester 항목(ok · error · age_sec)을 남긴다.
# 결과 : $OUT/samples.tsv · $OUT/summary.tsv (사건마다 : 랙 최대 · ok=false 초 · unreachable 초)
set -uo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
cd "$HERE/../../.."
TEMPLATES=${TEMPLATES:?원본 폴더}
EVENTS=${EVENTS:-"restart restart restart kill kill kill"}
GAP=${GAP:-90}
WARM=${WARM:-30}
SIGNAL=${SIGNAL:-logs}
INSTANCES=${INSTANCES:-500}
OUT=${OUT:-/tmp/monimo-lag-bench/restart-$(date +%m%d%H%M%S)}
API=localhost:${API_SERVER_HTTP_PORT:-8080}
INGESTER=localhost:18082
TOKEN=${MONIMO_INTERNAL_TOKEN:-local-internal-token}
mkdir -p "$OUT"
n=$(wc -w <<< "$EVENTS"); DURATION=$((WARM + n * GAP + 30))

age() { curl -fs --max-time 1 "http://$INGESTER/actuator/metrics/monimo.ingester.consumer.lag.age?tag=topic:$1" \
  | python3 -c 'import json,sys;print(json.load(sys.stdin)["measurements"][0]["value"])' 2> /dev/null || echo; }
selfcheck() { curl -fs --max-time 3 -H "X-Internal-Token: $TOKEN" "http://$API/api/v1/internal/self-check" \
  | python3 -c 'import json,sys; i=json.load(sys.stdin)["data"]["ingester"]; print("\t".join(str(i.get(k) if i.get(k) is not None else "") for k in ("ok","error","age_sec","max_sec")))' 2> /dev/null \
  || printf '\t\t\t'; }

echo "== G5 재시작 랙 · $SIGNAL 인스턴스 $INSTANCES · 사건 [$EVENTS] · ${GAP}초 간격 · 기록 $OUT"
docker rm -f monimo-lag-loadgen > /dev/null 2>&1
docker run -d --name monimo-lag-loadgen --network monimo-dev -v "$TEMPLATES:/templates" -v "$OUT:/out" \
  monimo-lag-loadgen:dev loadgen.py --instances "$INSTANCES" --signals "$SIGNAL" --duration "$DURATION" --workers 6 \
  --stats /out/loadgen.tsv > /dev/null

printf 't\tevent\tmax_lag_age\tok\terror\tsc_age\tmax_sec\n' > "$OUT/samples.tsv"
t0=$(date +%s); i=0; next=$WARM; ev=""
set -- $EVENTS
while [ $(($(date +%s) - t0)) -lt "$DURATION" ]; do
  t=$(($(date +%s) - t0)); mark=""
  if [ $# -gt 0 ] && [ "$t" -ge "$next" ]; then
    i=$((i + 1)); ev="$1-$i"; mark="$ev"; shift; next=$((next + GAP))
    case "$ev" in
      restart-*) (docker restart -t 30 monimo-dev-ingester-1 > /dev/null &) ;;
      kill-*) docker kill -s KILL monimo-dev-ingester-1 > /dev/null; (sleep 5; docker start monimo-dev-ingester-1 > /dev/null) & ;;
    esac
    echo "-- ${t}초 $ev"
  fi
  m=""; for tp in raw.traces raw.metrics raw.logs; do a=$(age $tp); [ -n "$a" ] && m=$(python3 -c "print(max(float('${m:-0}'),$a))"); done
  printf '%s\t%s\t%s\t%s\n' "$t" "${mark:-$ev}" "$m" "$(selfcheck)" >> "$OUT/samples.tsv"
  sleep 1
done
docker logs monimo-lag-loadgen > "$OUT/loadgen.log" 2>&1; docker rm -f monimo-lag-loadgen > /dev/null

# 사건마다 : 그 사건부터 다음 사건까지의 랙 최대 · ok=false(숫자가 기준을 넘음) 초 수 · unreachable/stale 초 수
python3 - "$OUT/samples.tsv" > "$OUT/summary.tsv" <<'PY'
import csv,sys,collections
rows=list(csv.DictReader(open(sys.argv[1]),delimiter='\t'))
s=collections.OrderedDict()
for r in rows:
    e=r['event'] or 'warm'; d=s.setdefault(e,{'max':0.0,'over':0,'err':0,'n':0})
    d['n']+=1
    if r['max_lag_age']: d['max']=max(d['max'],float(r['max_lag_age']))
    if r['ok']=='False' and not r['error']: d['over']+=1
    if r['error']: d['err']+=1
print('event\tseconds\tmax_lag_age\tok_false_sec(over threshold)\terror_sec(unreachable/stale)')
for e,d in s.items(): print(f"{e}\t{d['n']}\t{d['max']:.1f}\t{d['over']}\t{d['err']}")
PY
column -t -s $'\t' "$OUT/summary.tsv"
echo "== 끝 : $OUT"
