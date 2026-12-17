#!/usr/bin/env bash
# 재측정 7단계 (#332) : Collector 프로듀서의 압축 · linger.ms · batch.size 조합마다
# 쇼핑몰 서버 N대 분량의 OTLP 를 Collector 로 보내고, Kafka 로 나간 바이트 · Collector CPU · 프로듀서 대기 시간을 잰다.
#
#   TEMPLATES=~/monimo-lag-templates OUT=docs/seungjo/lag-bench/results/<날짜>/collector ./docs/seungjo/lag-bench/collector-sweep.sh
#
# 조합마다 Collector 를 그 설정으로 다시 띄우고, 부하를 RUN_SEC 동안 넣는다. 앞 WARM_SEC 는 빼고 나머지 구간의 차이만 쓴다.
# 프로듀서 값은 Collector 관리 포트의 /actuator/metrics/kafka.producer.* (Spring Boot 가 붙인 Kafka 클라이언트 지표) 에서 읽는다
set -uo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
cd "$HERE/../../.."
TEMPLATES=${TEMPLATES:?capture.py 가 떠 둔 원본 폴더}
OUT=${OUT:?결과 폴더}
LOADS=${LOADS:-"500 2000"}
COMPRESSIONS=${COMPRESSIONS:-"none zstd"}
LINGERS=${LINGERS:-"0 5 20"}
BATCHES=${BATCHES:-"16384 65536"}
RUN_SEC=${RUN_SEC:-150}
WARM_SEC=${WARM_SEC:-30}
WORKERS=${WORKERS:-6}
mkdir -p "$OUT"
OUT=$(cd "$OUT" && pwd) # 절대 경로로 : 부하 컨테이너에 폴더를 붙일 때 쓴다
M=http://localhost:18081/actuator/metrics

# 지표 하나 : 이름 · 통계(VALUE · COUNT · TOTAL 등). 클라이언트가 여럿이면 measurements 가 합으로 나온다
metric() { curl -fs --max-time 2 "$M/$1" | python3 -c 'import json,sys;print(json.load(sys.stdin)["measurements"][0]["value"])' 2> /dev/null || echo nan; }

collector_up() { # $1 압축 $2 linger $3 batch
  COLLECTOR_COMPRESSION_TYPE=$1 COLLECTOR_LINGER_MS=$2 COLLECTOR_BATCH_SIZE=$3 \
    docker compose --profile collector up -d --no-deps --no-build --force-recreate --wait collector > /dev/null 2>&1 \
    || { echo "-- Collector 를 못 띄웠다"; exit 1; }
  local env; env=$(docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' monimo-dev-collector-1 | grep -E 'COMPRESSION|LINGER|BATCH_SIZE' | tr '\n' ' ')
  echo "   $env"
}

printf 'load\tcompression\tlinger_ms\tbatch_size\trecords_per_s\tout_bytes_per_s\tbytes_per_record\tcompression_rate\tbatch_size_avg\tqueue_ms_avg\tqueue_ms_max\trequests_per_s\tcollector_cpu_avg\tcollector_cpu_p95\tloadgen_cpu_avg\terrors\n' > "$OUT/summary.tsv"
for n in $LOADS; do
  for c in $COMPRESSIONS; do for l in $LINGERS; do for b in $BATCHES; do
    name="n$n-$c-l$l-b$b"; dir="$OUT/$name"; mkdir -p "$dir"
    echo "== $(date +%H:%M:%S) $name"
    collector_up "$c" "$l" "$b"
    docker rm -f monimo-lag-loadgen > /dev/null 2>&1
    docker run -d --name monimo-lag-loadgen --network monimo-dev -v "$TEMPLATES:/templates" -v "$dir:/out" \
      monimo-lag-loadgen:dev loadgen.py --instances "$n" --signals traces,metrics,logs --duration "$RUN_SEC" \
      --workers "$WORKERS" --stats /out/loadgen.tsv > /dev/null || { echo "-- 부하 도구를 못 띄웠다"; exit 1; }
    start=$(date +%s); : > "$dir/cpu.tsv"
    while [ $(( $(date +%s) - start )) -lt "$WARM_SEC" ]; do
      docker stats --no-stream --format '{{.Name}}\t{{.CPUPerc}}' monimo-dev-collector-1 monimo-lag-loadgen | sed "s/^/warm\t/" >> "$dir/cpu.tsv"
    done
    r0=$(metric kafka.producer.record.send.total); b0=$(metric kafka.producer.outgoing.byte.total); q0=$(metric kafka.producer.request.total); e0=$(metric kafka.producer.record.error.total); t0=$(date +%s)
    while [ $(( $(date +%s) - start )) -lt $((RUN_SEC - 5)) ]; do
      docker stats --no-stream --format '{{.Name}}\t{{.CPUPerc}}' monimo-dev-collector-1 monimo-lag-loadgen | sed "s/^/run\t/" >> "$dir/cpu.tsv"
    done
    r1=$(metric kafka.producer.record.send.total); b1=$(metric kafka.producer.outgoing.byte.total); q1=$(metric kafka.producer.request.total); e1=$(metric kafka.producer.record.error.total); t1=$(date +%s)
    cr=$(metric kafka.producer.compression.rate.avg); bs=$(metric kafka.producer.batch.size.avg)
    qa=$(metric kafka.producer.record.queue.time.avg); qm=$(metric kafka.producer.record.queue.time.max)
    docker wait monimo-lag-loadgen > /dev/null 2>&1; docker logs monimo-lag-loadgen > "$dir/loadgen.log" 2>&1
    python3 - "$n" "$c" "$l" "$b" "$r0" "$r1" "$b0" "$b1" "$q0" "$q1" "$e0" "$e1" "$t0" "$t1" "$cr" "$bs" "$qa" "$qm" "$dir/cpu.tsv" >> "$OUT/summary.tsv" <<'PY'
import sys
n,c,l,b,r0,r1,b0,b1,q0,q1,e0,e1,t0,t1,cr,bs,qa,qm,cpu=sys.argv[1:]
f=lambda x: float(x)
dt=f(t1)-f(t0); recs=(f(r1)-f(r0))/dt; byts=(f(b1)-f(b0))/dt; reqs=(f(q1)-f(q0))/dt; errs=f(e1)-f(e0)
col=[];lg=[]
for line in open(cpu):
    p=line.rstrip('\n').split('\t')
    if len(p)<3 or p[0]!='run': continue
    v=float(p[2].rstrip('%'))
    (col if 'collector' in p[1] else lg).append(v)
col.sort()
avg=lambda a: sum(a)/len(a) if a else float('nan')
p95=col[int(len(col)*.95)] if col else float('nan')
print('\t'.join([n,c,l,b,f'{recs:.0f}',f'{byts:.0f}',f'{byts/recs:.0f}' if recs else 'nan',f'{f(cr):.3f}',f'{f(bs):.0f}',f'{f(qa):.2f}',f'{f(qm):.0f}',f'{reqs:.0f}',f'{avg(col)/100:.2f}',f'{p95/100:.2f}',f'{avg(lg)/100:.2f}',f'{errs:.0f}']))
PY
    tail -1 "$OUT/summary.tsv"
  done; done; done
done
# 끝나면 Collector 를 기본값(compose)으로 되돌린다
docker compose --profile collector up -d --no-deps --no-build --force-recreate --wait collector > /dev/null 2>&1
echo "== 끝 : $OUT/summary.tsv (Collector 는 compose 기본값으로 되돌렸다)"
