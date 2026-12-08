#!/usr/bin/env bash
# G5 의 쿠버네티스 판 : 목표 부하를 넣는 동안 Ingester 를 다시 띄우고, 랙과 자기 점검을 1초마다 남긴다 (compose 판 ../restart_lag.sh)
#
#   TEMPLATES=~/monimo-lag-templates ./docs/seungjo/lag-bench/k8s/restart_lag.sh
#   EVENTS="" WARM=180 ...   사건 없이 평소 랙만 잰다
#
# 사건 (compose 판과 뜻을 맞췄다)
#   restart : kubectl rollout restart (배포와 같다 : 새 파드가 Ready 가 된 뒤 옛 파드에 SIGTERM)
#   kill    : 파드를 --grace-period=0 --force 로 지운다 (갑자기 죽음). ReplicaSet 이 곧바로 새 파드를 띄운다
#             compose 판은 kill -9 뒤 5초 있다 다시 띄웠다 : 여기서는 쿠버네티스가 띄우는 대로 둔다
#             실측(2026-12-08) : 랙 약 7초. kubelet 이 먼저 SIGTERM 을 보내 Ingester 가 그룹을 정상으로 나가는 것으로 보인다
#   kill9   : Docker Desktop 에서 Ingester 컨테이너에 SIGKILL 을 바로 보낸다 (노드 장애 · 메모리 초과로 죽는 것과 같다)
#             파드는 그대로이고 kubelet 이 같은 파드 안에서 컨테이너를 다시 띄운다. docker-desktop 에서만 된다
#             컨테이너 안에서 kill -9 1 은 안 된다 : 리눅스가 네임스페이스의 PID 1 을 자기 안에서 오는 SIGKILL 로부터 막는다
# 결과 : $OUT/samples.tsv · $OUT/summary.tsv (사건마다 : 랙 최대 · ok=false 초 · unreachable 초) · loadgen.tsv · loadgen.log
HERE=$(cd "$(dirname "$0")" && pwd)
. "$HERE/lib.sh"
TEMPLATES=${TEMPLATES:?원본 폴더 (../loadgen/README.md 「실행」 의 capture.py)}
EVENTS=${EVENTS-"restart restart restart kill kill kill"}
GAP=${GAP:-90}
WARM=${WARM:-30}
SIGNAL=${SIGNAL:-logs}
INSTANCES=${INSTANCES:-500}
OUT=${OUT:-$HOME/monimo-lag-bench/k8s-restart-$(date +%m%d%H%M%S)}
LOAD=monimo-lag-loadgen
mkdir -p "$OUT"
n=$(wc -w <<< "$EVENTS"); DURATION=$((WARM + n * GAP + 30))

cleanup() { pf_stop; kubectl -n $APM delete pod $LOAD --ignore-not-found --wait=false > /dev/null 2>&1; }
trap cleanup EXIT
pf_up
# 가짜 서비스를 등록해 샘플링 1% 를 건다 (트레이스가 아니면 영향 없다). Collector 는 비율을 30초마다 다시 읽는다
register_services $(( (INSTANCES + 9) / 10 > 50 ? (INSTANCES + 9) / 10 : 50 )) > /dev/null || fail "가짜 서비스 등록 실패"
case "$SIGNAL" in *traces*) sleep 35 ;; esac

echo "== k8s 재시작 랙 · $SIGNAL 인스턴스 $INSTANCES · 사건 [$EVENTS] · ${GAP}초 간격 · 기록 $OUT"
loadgen_start $LOAD "$TEMPLATES" "$OUT" --instances "$INSTANCES" --signals "$SIGNAL" --duration "$DURATION" --workers 6 --stats /out/loadgen.tsv

printf 't\tevent\tmax_lag_age\tok\terror\tsc_age\tmax_sec\n' > "$OUT/samples.tsv"
t0=$(date +%s); i=0; next=$WARM; ev=""
set -- $EVENTS
while [ $(($(date +%s) - t0)) -lt "$DURATION" ]; do
  t=$(($(date +%s) - t0)); mark=""
  if [ $# -gt 0 ] && [ "$t" -ge "$next" ]; then
    i=$((i + 1)); ev="$1-$i"; mark="$ev"; shift; next=$((next + GAP))
    case "$ev" in
      restart-*) kubectl -n $APM rollout restart deploy/ingester > /dev/null ;;
      kill-*) kubectl -n $APM delete pod -l app.kubernetes.io/name=ingester --grace-period=0 --force --wait=false > /dev/null 2>&1 ;;
      kill9-*) docker ps -q --filter 'name=^k8s_ingester_ingester-' | xargs -r docker kill -s KILL > /dev/null ;;
    esac
    echo "-- ${t}초 $ev"
  fi
  printf '%s\t%s\t%s\t%s\n' "$t" "${mark:-$ev}" "$(max_lag_age)" "$(selfcheck)" >> "$OUT/samples.tsv"
  sleep 1
done
loadgen_stop $LOAD "$OUT/loadgen.log"

# 사건마다 : 그 사건부터 다음 사건까지의 랙 최대 · ok=false(숫자가 기준을 넘음) 초 수 · unreachable/stale 초 수
python3 - "$OUT/samples.tsv" > "$OUT/summary.tsv" <<'PY'
import csv,sys,collections
rows=list(csv.DictReader(open(sys.argv[1]),delimiter='\t'))
s=collections.OrderedDict()
for r in rows:
    e=r['event'] or 'warm'; d=s.setdefault(e,{'max':0.0,'over':0,'err':0,'n':0,'ages':[]})
    d['n']+=1
    if r['max_lag_age']:
        a=float(r['max_lag_age']); d['max']=max(d['max'],a); d['ages'].append(a)
    if r['ok']=='False' and not r['error']: d['over']+=1
    if r['error']: d['err']+=1
p95=lambda v: sorted(v)[max(0,int(len(v)*0.95+0.5)-1)] if v else 0.0
print('event\tseconds\tmax_lag_age\tp95_lag_age\tok_false_sec(over threshold)\terror_sec(unreachable/stale)')
for e,d in s.items(): print(f"{e}\t{d['n']}\t{d['max']:.1f}\t{p95(d['ages']):.2f}\t{d['over']}\t{d['err']}")
PY
column -t -s $'\t' "$OUT/summary.tsv"
echo "== 끝 : $OUT"
